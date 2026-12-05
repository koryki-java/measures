package ai.koryki.measure.generator;

import ai.koryki.catalog.Tables;
import ai.koryki.catalog.domain.Attribute;
import ai.koryki.catalog.domain.Entity;
import ai.koryki.catalog.domain.Model;
import ai.koryki.catalog.schema.Column;
import ai.koryki.catalog.schema.Concept;
import ai.koryki.catalog.schema.Schema;
import ai.koryki.catalog.schema.Table;
import ai.koryki.catalog.schema.TableIdentifier;
import ai.koryki.catalog.types.ConceptResolver;
import ai.koryki.iql.functions.FunctionCatalog;
import ai.koryki.iql.functions.FunctionDefinition;
import ai.koryki.iql.functions.FunctionKind;
import ai.koryki.iql.functions.StandardFunctions;
import ai.koryki.kql.KQLParser;
import ai.koryki.kql.KQLReader;
import ai.koryki.measure.Measures;
import ai.koryki.measure.catalog.FilterDirection;
import ai.koryki.measure.catalog.Measure;
import ai.koryki.measure.catalog.MeasureCatalog;
import ai.koryki.measure.catalog.MeasureDomain;
import ai.koryki.measure.catalog.RelationDirection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;

/**
 * Rewrites a KQL query that reads measures with {@code agg(alias.measure)} into KQL without {@code
 * agg}: KQL in, KQL out, no dialect involved. Each measure counts each row of its table once per
 * group, however the query joins or filters.
 *
 * <p>The shape, per table alias that has a measure in the query (see {@code docs/REWRITE.md}):
 *
 * <ol>
 *   <li>a <em>distinct layer</em>: the original {@code FIND} tree and its row filters, with {@code
 *       FETCH DISTINCT} of the row identity, the group keys and the columns the measures read;
 *   <li>an <em>aggregate block</em>: the measure expressions over that layer, grouped by the keys;
 *   <li>a <em>union block</em> that pads the aggregate blocks with typed NULLs and joins them;
 *   <li>the outer query: the keys, and {@code max} of every measure column.
 * </ol>
 *
 * <p>Supported now: each {@code SELECT} that reads a measure (also in a {@code WITH} block, a
 * scalar sub-query or a branch of a set operation, see {@code Driver}), with inner and optional
 * ({@code +}) links, group keys as plain expressions, {@code agg} in {@code FETCH} (also inside
 * scalar expressions) and in top-level {@code AND} conjuncts of {@code FILTER} (those become {@code
 * HAVING}), sort and limit. Anything else is refused with a violation that says why; the query is
 * never guessed at.
 *
 * <p>With an optional link a layer holds NULL-padded rows (their identity is NULL). They add
 * nothing to a measure: {@code sum}, {@code avg} and {@code count(x)} skip the NULLs, and {@code
 * count()} is written as the count of the identity. A group whose rows are all padded stays, with
 * the empty-input value of each measure (0 for a count, NULL for the others).
 *
 * <p>The measure expression comes from a file and is not trusted. It is parsed as an expression of
 * its own and only its bare column names are replaced; its text is never pasted into the query
 * unparsed.
 */
public final class AggRewriter {

    private static final System.Logger LOG = System.getLogger(AggRewriter.class.getName());

    private static final Pattern AGG = Pattern.compile("(?<![a-z0-9])agg\\s*\\(");

    /** The names of the blocks the rewriter generates, with the prefix of a later select. */
    private static final Pattern GENERATED =
            Pattern.compile(
                    "(?<![A-Za-z0-9_])(?:q[0-9]+)?agg(?:[dm][0-9]+(?:s[0-9]+)?|u|r)(?![A-Za-z0-9_])");

    private final Model model;
    private final Schema schema;
    private final MeasureCatalog measures;
    private final ConceptResolver concepts;
    private final FunctionCatalog functions;
    private final boolean shortcuts;
    private final boolean keepBlocks;
    // rooted(): each measure's layer is rooted at its own table, see domainOf
    private final boolean rooted;
    // the direction a filter travels along a link or relation, by lower-case name; rooted() only
    private final Map<String, FilterDirection> directions;

    /** With koryki's standard function catalog: what is an aggregate is decided there. */
    public AggRewriter(Schema schema, Model model, MeasureCatalog measures) {
        this(schema, model, measures, StandardFunctions.canonical());
    }

    /**
     * @param functions the function catalog that says which functions are aggregates; pass the one
     *     of the dialect in use if it differs from the standard one
     */
    public AggRewriter(
            Schema schema, Model model, MeasureCatalog measures, FunctionCatalog functions) {
        this(
                schema,
                model,
                measures,
                functions,
                true,
                true,
                measures != null && measures.getDomain() == MeasureDomain.ROOTED,
                catalogDirections(measures));
    }

    /** The directions of the catalog, by lower-case name of the relation. */
    private static Map<String, FilterDirection> catalogDirections(MeasureCatalog measures) {
        Map<String, FilterDirection> out = new java.util.HashMap<>();
        if (measures != null) {
            for (RelationDirection d : measures.getRelations()) {
                out.put(d.getName().toLowerCase(java.util.Locale.ROOT), d.getFilterDirection());
            }
        }
        return Map.copyOf(out);
    }

    private AggRewriter(
            Schema schema,
            Model model,
            MeasureCatalog measures,
            FunctionCatalog functions,
            boolean shortcuts,
            boolean keepBlocks,
            boolean rooted,
            Map<String, FilterDirection> directions) {
        this.shortcuts = shortcuts;
        this.keepBlocks = keepBlocks;
        this.rooted = rooted;
        this.directions = directions;
        this.functions = functions;
        this.schema = schema;
        this.model = model;
        this.measures = measures;
        this.concepts = new ConceptResolver(schema);
    }

    /**
     * The same rewriter without the plain form for queries that cannot fan out (see {@code
     * fanOutFree}): every query gets the layers. The two forms must give the same rows; this is the
     * general form to compare the shortcut against, and the way out should it ever be wrong.
     */
    public AggRewriter layered() {
        return new AggRewriter(
                schema, model, measures, functions, false, keepBlocks, rooted, directions);
    }

    /**
     * The same rewriter with a domain of its own for every measure, as Apache Ossie's layer 3 has
     * it. By default every measure layer holds the whole source graph of the query, so all measures
     * are evaluated over the same rows. Here the layer of a measure starts at the table of the
     * measure, and only the links to the tables its group keys and filters read are added:
     *
     * <ul>
     *   <li>a filter on another table reaches the measure only along links that let it flow (see
     *       {@link FilterDirection}); then the links to it are inner links and the filter restricts
     *       the rows of the measure. Where it cannot flow the filter is not applied to this
     *       measure;
     *   <li>a group key on another table is joined with optional links, so a row with no partner
     *       stays in a NULL group; where the key cannot be reached the table is crossed in, so that
     *       every row is counted in every group.
     * </ul>
     *
     * The links of the query say which tables and relationships are meant. How a row without a
     * partner is treated is not taken from them (a {@code +} or its absence): the directions say
     * it. A query with a {@code FULL} or {@code CROSS} link, a link with columns written out, or a
     * correlated sub-query is refused. The plain form is not used: every query gets layers.
     *
     * @param byName the direction of a filter along a relation, by the name of the relation or of
     *     the link that follows it; one that is not in it is {@link FilterDirection#BOTH}. It
     *     replaces what the catalog says.
     */
    public AggRewriter rooted(Map<String, FilterDirection> byName) {
        return new AggRewriter(
                schema,
                model,
                measures,
                functions,
                false,
                keepBlocks,
                true,
                resolve(schema, model, byName));
    }

    /**
     * The same rewriter with the domain every query has by default: the source graph of the query,
     * as written, for every measure. Whatever the catalog says about the domain and the directions
     * is not used.
     */
    public AggRewriter shared() {
        return new AggRewriter(
                schema, model, measures, functions, shortcuts, keepBlocks, false, Map.of());
    }

    /**
     * Each name is the name of a relation of the schema, or of a link of the model that follows one
     * relation, and becomes the lower-case name of that relation: so it does not matter how a query
     * writes the link, or whether it names it at all.
     *
     * @throws IllegalArgumentException for a name that is neither, a link that follows several
     *     relations, or two names for one relation that disagree
     */
    private static Map<String, FilterDirection> resolve(
            Schema schema, Model model, Map<String, FilterDirection> byName) {
        Map<String, FilterDirection> out = new java.util.HashMap<>();
        for (var entry : byName.entrySet()) {
            String name = entry.getKey();
            List<String> relations = new ArrayList<>();
            if (schema.getRelations() != null) {
                for (var r : schema.getRelations()) {
                    if (name.equalsIgnoreCase(r.getName())) {
                        relations.add(r.getName());
                    }
                }
            }
            if (relations.isEmpty() && model.getLinks() != null) {
                for (var l : model.getLinks()) {
                    if (name.equalsIgnoreCase(l.getName()) && l.getRelations() != null) {
                        relations.addAll(l.getRelations());
                    }
                }
                if (relations.size() > 1) {
                    throw new IllegalArgumentException(
                            "'"
                                    + name
                                    + "' is a link that follows several relations; name one of them: "
                                    + relations);
                }
            }
            if (relations.isEmpty()) {
                throw new IllegalArgumentException(
                        "'"
                                + name
                                + "' is neither a relation of the schema nor a link of the model");
            }
            String key = relations.get(0).toLowerCase(java.util.Locale.ROOT);
            FilterDirection before = out.put(key, entry.getValue());
            if (before != null && before != entry.getValue()) {
                throw new IllegalArgumentException(
                        "two names for relation '" + relations.get(0) + "' disagree: " + name);
            }
        }
        return Map.copyOf(out);
    }

    /**
     * The same rewriter that expands the {@code WITH} blocks a measure passes through into one
     * query, instead of keeping them. By default the blocks stay, as in Ossie's own expansion, and
     * the select that evaluates {@code agg()} aggregates their columns; this is the compact form,
     * and the form every pass-through can be written in (see {@code passThrough}). The two give the
     * same rows.
     */
    public AggRewriter flat() {
        return new AggRewriter(
                schema, model, measures, functions, shortcuts, false, rooted, directions);
    }

    /**
     * The type of a measure, as the database will give it: the measure is read in a probe query
     * over its entity (and the entities a derived measure reads, crossed in), the query is
     * rewritten, and core types the column. Not a guess from the measure's concept: a derived
     * measure's type follows from its expression ({@code to_double(a) / b}).
     *
     * @throws IllegalArgumentException if the measure is not found or the probe is refused
     */
    public ai.koryki.catalog.types.TypeDescriptor typeOf(String entity, String measure) {
        Entity e =
                model.getEntity(entity)
                        .orElseThrow(
                                () -> new IllegalArgumentException("unknown entity " + entity));
        TableIdentifier table = Tables.identifier(e);
        Measure m =
                Measures.find(measures, table, measure)
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "table '"
                                                        + table
                                                        + "' has no measure '"
                                                        + measure
                                                        + "'"));
        List<String> entities = new ArrayList<>(List.of(entity));
        Matcher reads =
                Pattern.compile("(?<![a-z_0-9])agg\\s*\\(\\s*([a-z_][a-z_0-9]*)\\.")
                        .matcher(m.getExpression());
        while (reads.find()) {
            if (!entities.contains(reads.group(1))) {
                entities.add(reads.group(1));
            }
        }
        StringBuilder probe = new StringBuilder("FIND " + entities.get(0) + " p1");
        for (int i = 1; i < entities.size(); i++) {
            probe.append(", CROSS ").append(entities.get(i)).append(" p").append(i + 1);
        }
        probe.append(" FETCH agg(p1.").append(measure).append(") x");
        Rewritten r = rewrite(probe.toString());
        if (!r.ok()) {
            throw new IllegalArgumentException(
                    "measure '" + table + "." + measure + "': " + r.violations());
        }
        var transpiler =
                new ai.koryki.kql.KQLTranspiler(
                        r.kql(),
                        new ai.koryki.iql.LinkResolver(
                                java.util.Locale.ENGLISH, schema, model, true),
                        functions);
        var type =
                transpiler.infos(ai.koryki.kql.HeaderInfo::new).stream()
                        .findFirst()
                        .map(ai.koryki.kql.HeaderInfo::getTypeDescriptor)
                        .orElse(null);
        if (type == null) {
            throw new IllegalArgumentException(
                    "measure '" + table + "." + measure + "': its type could not be derived");
        }
        return type;
    }

    // a call of agg(), not a longer name that ends in it
    private static final Pattern DERIVED = Pattern.compile("(?<![a-z_0-9])agg\\s*\\(");

    private static final java.util.Set<String> NUMERIC =
            java.util.Set.of("INTEGER", "SMALLINT", "BIGINT", "DECIMAL", "FLOAT", "DOUBLE");

    /**
     * A measure that declares a concept must declare a type of the kind the expression gives:
     * numbers for numbers, not text for a ratio. The precision inside the numbers is the concept's
     * to say.
     *
     * @throws IllegalArgumentException for a measure whose declared type family is of another kind
     *     than the derived one
     */
    public void checkDeclaredType(String entity, String measure) {
        Entity e = model.getEntity(entity).orElseThrow();
        TableIdentifier table = Tables.identifier(e);
        Measure m = Measures.find(measures, table, measure).orElseThrow();
        Concept c = m.getConcept();
        if (c == null && m.getConceptRef() != null) {
            c = concepts.concept(m.getConceptRef());
        }
        if (c == null || c.getTypeFamily() == null) {
            return;
        }
        String derived = typeOf(entity, measure).getTypeFamily().name();
        String declared = c.getTypeFamily();
        boolean sameKind =
                declared.equals(derived)
                        || (NUMERIC.contains(declared) && NUMERIC.contains(derived));
        if (!sameKind) {
            throw new IllegalArgumentException(
                    "measure '"
                            + table
                            + "."
                            + measure
                            + "': the concept says "
                            + declared
                            + ", the expression gives "
                            + derived);
        }
    }

    private KQLParser.QueryContext parse(String text) {
        try {
            KQLReader reader = new KQLReader(text, true);
            KQLParser.QueryContext ctx = reader.getQuery();
            if (!reader.getPanic().isEmpty()) {
                var at = reader.getPanic().get(0);
                throw new Refusal("syntax error in the query").panic(at.getLine(), at.getCol());
            }
            return ctx;
        } catch (Refusal r) {
            throw r;
        } catch (java.io.IOException e) {
            // reading from a string: not a fault of the query
            throw new java.io.UncheckedIOException(e);
        } catch (ai.koryki.antlr.KorykiaiException e) {
            // what the reader throws for a query it cannot read; anything else is a bug and is
            // not dressed up as a syntax error
            Refusal r = new Refusal("syntax error: " + firstLine(e.getMessage()));
            if (e instanceof ai.koryki.antlr.PositionException pe) {
                r.panic(pe.getLine(), pe.getPos());
            } else if (e instanceof ai.koryki.antlr.RangeException re && re.getRange() != null) {
                r.panic(re.getRange().getStart().getLine(), re.getRange().getStart().getPos());
            }
            throw r;
        }
    }

    public Rewritten rewrite(String kql) {
        if (kql == null || !AGG.matcher(kql).find()) {
            return Rewritten.unchanged(kql);
        }
        try {
            reservedCharacters(kql);
            int cut = visualizeStart(kql);
            if (cut < 0) {
                return new Driver(passThrough(kql)).run();
            }
            // A VISUALIZE clause is not part of what is rewritten: cut off before, put back after.
            String data = kql.substring(0, cut).stripTrailing();
            if (!AGG.matcher(data).find()) {
                return Rewritten.unchanged(kql);
            }
            Rewritten r = new Driver(passThrough(data)).run();
            return new Rewritten(
                    r.kql() + "\n" + kql.substring(cut),
                    r.columns(),
                    r.violations(),
                    r.map().withTail(kql, cut, "\n"),
                    r.problems());
        } catch (Refusal r) {
            if (!r.located()) {
                r.from = 0;
                r.to = Math.max(0, kql.length() - 1);
            }
            return Rewritten.refused(r.getMessage(), SourceMap.range(kql, r.from, r.to));
        } catch (RuntimeException e) {
            // A bug of the rewriter, not a fault of the query. Reported as a refusal of the whole
            // query, so that the caller answers with a message and not with an exception, and
            // logged, so that it does not stay unseen.
            LOG.log(System.Logger.Level.ERROR, "agg() rewriter failed on: " + kql, e);
            return Rewritten.refused(
                    "internal error in the rewriter of agg(): " + e,
                    SourceMap.range(kql, 0, Math.max(0, kql.length() - 1)));
        }
    }

    /**
     * The rewriter marks the text it carries over with three private-use characters; a query that
     * holds one itself (in a string, say) would be taken apart at the wrong place. Refused.
     */
    private static void reservedCharacters(String kql) {
        for (int i = 0; i < kql.length(); i++) {
            char c = kql.charAt(i);
            if (c >= '\uE000' && c <= '\uE002') {
                Refusal r =
                        new Refusal(
                                String.format(
                                        "the query contains the character U+%04X, which agg()"
                                                + " reserves for itself",
                                        (int) c));
                r.from = i;
                r.to = i;
                throw r;
            }
        }
    }

    /**
     * Where the VISUALIZE clause starts, or -1 where there is none or the query will not parse. The
     * clause belongs to the larger grammar of koryki-kqlvisualize, which this project does not
     * compile against, so it is found by the name of its node.
     */
    private int visualizeStart(String kql) {
        try {
            KQLParser.QueryContext q = parse(kql);
            for (int i = 0; i < q.getChildCount(); i++) {
                if (q.getChild(i) instanceof ParserRuleContext c
                        && "VisualizeClauseContext".equals(c.getClass().getSimpleName())) {
                    return c.getStart().getStartIndex();
                }
            }
        } catch (Refusal r) {
            // reported with its position by the rewrite itself
        }
        return -1;
    }

    /**
     * Whether the catalog knows the function as an aggregate (kind AGGREGATE, not a window
     * function).
     */
    private boolean isAggregate(String name) {
        for (FunctionDefinition d : functions.overloads(name)) {
            if (d.getKind() == FunctionKind.AGGREGATE) {
                return true;
            }
        }
        return false;
    }

    private static final class Refusal extends RuntimeException {
        // where it is in the input of the Run that threw it (relative) or, once known, in the
        // user's query (absolute); -1 when not yet known
        int from = -1;
        int to = -1;
        // line and column (1-based) of the token the parser stopped at; 0 when unknown
        int panicFrom = -1;
        int panicTo = -1;

        Refusal(String message) {
            super(message, null, false, false);
        }

        Refusal panic(int line, int col) {
            panicFrom = line;
            panicTo = col;
            return this;
        }

        boolean located() {
            return from >= 0;
        }

        /** Where it is, in the user's query: the span of {@code ctx} of the input {@code in}. */
        void locate(ParserRuleContext ctx, Mapped in) {
            if (located()) {
                return;
            }
            int[] span;
            if (in.length() == 0) {
                span = new int[] {0, 0};
            } else if (ctx == null || ctx.start == null || ctx.stop == null) {
                span = in.span(0, in.length() - 1);
            } else {
                span =
                        in.span(
                                Math.min(ctx.start.getStartIndex(), in.length() - 1),
                                Math.min(ctx.stop.getStopIndex(), in.length() - 1));
            }
            from = span[0];
            to = span[1];
        }
    }

    // ---------------------------------------------------------------------------------------

    /** One table alias of the query that has measures: its layer and aggregate block. */
    private static final class Layer {
        final int n;
        final String alias;
        final Entity entity;
        final Table table;
        final List<String> identity = new ArrayList<>(); // attribute names
        boolean keyless; // the table has no primary key: no identity, so no layers
        final Map<String, String> args = new LinkedHashMap<>(); // attribute -> cN
        final List<Use> uses = new ArrayList<>();
        // the tables its measures read besides their own, by "via entity": see MeasureJoin
        final Map<String, Joined> joined = new LinkedHashMap<>();

        Layer(int n, String alias, Entity entity, Table table) {
            this.n = n;
            this.alias = alias;
            this.entity = entity;
            this.table = table;
        }

        String arg(String attribute) {
            return args.computeIfAbsent(attribute, a -> "c" + (args.size() + 1));
        }
    }

    /** A table joined into a layer for a measure: the alias it has there, and its entity. */
    private record Joined(String alias, Entity entity, Table table, String via, String from) {}

    /** One measure read through one alias, and its output column {@code vN}. */
    private static final class Use {
        final Layer layer;
        final Measure measure;
        final int n;
        String expression; // over the layer: bare names replaced by x.cN
        String direct; // over the table's own alias: bare names replaced by alias.attribute
        // the joined tables of the measure, by the alias its expression gives them
        final Map<String, Joined> joins = new LinkedHashMap<>();
        KQLParser.FunctionContext call; // the first agg(...) that reads it, for the source map

        Use(Layer layer, Measure measure, int n) {
            this.layer = layer;
            this.measure = measure;
            this.n = n;
        }

        String column() {
            return "v" + n;
        }
    }

    /** A derived measure in one query: its expression, and the uses of the measures it reads. */
    private record Derived(
            Measure measure,
            KQLParser.ExpressionContext expression,
            KQLParser.QueryContext tree, // keeps the expression's token stream alive
            Map<KQLParser.FunctionContext, Use> leaves) {}

    private final class Run {
        private final String kql;
        private final Mapped in;
        private KQLParser.SelectContext select;
        // what it is working on: where a refusal that names nothing is put
        private ParserRuleContext focus;
        private final Map<String, String> entityOfAlias = new LinkedHashMap<>();
        private final Map<String, Layer> layers = new LinkedHashMap<>();
        private final Map<String, Use> uses = new LinkedHashMap<>();
        // measures that are made of other measures (agg(pet.pet_count) / agg(emp.emp_count)),
        // by alias.name; they have no layer of their own, only the measures they read have
        private final Map<String, Derived> derived = new LinkedHashMap<>();
        private final Map<String, OutputColumn> columns = new LinkedHashMap<>();
        // An optional link (+) in the source graph: a layer then holds NULL-padded rows.
        private boolean outer;
        // FETCH ROLLUP: one evaluation per grouping set, the keys dropped from the right.
        private boolean rollup;
        // FETCH DISTINCT, passed on to the query that reads the blocks
        private boolean distinct;
        // the query needs no layers: see fanOutFree()
        private boolean direct;
        // a group key that reads no column ('total'): grouped by in the plain form, which some
        // databases refuse (PostgreSQL: non-integer constant in GROUP BY)
        private boolean constantKey;
        private final List<KQLParser.FieldContext> keyFields = new ArrayList<>();
        private final List<KQLParser.ExpressionContext> keyExprs = new ArrayList<>();
        // the row conjuncts of the FILTER, in the order of the texts passed to build()
        private final List<KQLParser.Logical_expressionContext> rowParts = new ArrayList<>();

        // the names of its blocks, so that several selects of one query do not clash
        private final String prefix;
        // what it produced: the blocks, and the query that reads them
        private List<String> blocks;
        private String finalQuery;

        Run(Mapped in, String prefix) {
            this.in = in;
            this.kql = in.text;
            this.prefix = prefix;
        }

        Mapped decode(String marked) {
            return Mapped.decode(marked, in);
        }

        Rewritten run() {
            try {
                return run0();
            } catch (Refusal r) {
                r.locate(focus != null ? focus : select, in);
                throw r;
            }
        }

        private Rewritten run0() {
            KQLParser.QueryContext query = parse(kql);
            focus = query;
            if (query.WITH() != null) {
                throw new Refusal("a query with its own WITH blocks is not supported yet");
            }
            if (query.set() == null || query.set().select() == null) {
                throw new Refusal("a set operation or a bracketed query is not supported yet");
            }
            select = query.set().select();
            focus = select;
            sources();

            KQLParser.FetchClauseContext fetch = select.fetchClause();
            focus = fetch != null ? fetch : select;
            if (fetch == null) {
                throw new Refusal("agg() needs a FETCH clause");
            }
            rollup = fetch.ROLLUP() != null;
            // After the grouping every row differs in its keys, so DISTINCT removes nothing; it
            // is passed on as written. Not with ROLLUP: a group whose key is NULL can then look
            // like the total row, and DISTINCT would merge the two.
            distinct = fetch.DISTINCT() != null;
            if (distinct && rollup) {
                throw new Refusal(
                        "FETCH DISTINCT with ROLLUP is not supported: a total row can equal a group"
                                + " whose key is NULL");
            }

            // The filter: row predicates go into the layers, predicates on measures become HAVING.
            List<String> rows = new ArrayList<>();
            List<KQLParser.Logical_expressionContext> having = new ArrayList<>();
            if (select.filterClause() != null) {
                List<KQLParser.Logical_expressionContext> parts = new ArrayList<>();
                conjuncts(select.filterClause().logical_expression(), parts);
                for (var part : parts) {
                    if (aggCalls(part).isEmpty()) {
                        String text = copy(part);
                        rows.add(part.unary_logical_expression() != null ? text : "(" + text + ")");
                        rowParts.add(part);
                    } else {
                        having.add(part);
                    }
                }
            }

            // The fetch items: keys, and items that read measures.
            List<KQLParser.FetchItemContext> items = fetch.fetchItem();
            List<String> keys = new ArrayList<>(); // expression text per key
            Map<KQLParser.FetchItemContext, Integer> keyOf = new LinkedHashMap<>();
            boolean any = !having.isEmpty();
            for (var item : items) {
                focus = item;
                var e = item.expression();
                if (!aggCalls(e).isEmpty()) {
                    any = true;
                    noRawAggregate(e);
                    noFieldsOutsideAgg(e, "a FETCH item that reads a measure also reads a column");
                    for (var call : aggCalls(e)) {
                        use(call);
                    }
                } else {
                    if (rawAggregate(e)) {
                        throw new Refusal(
                                "a plain aggregate next to agg() is not supported: '"
                                        + text(e)
                                        + "'");
                    }
                    keyOf.put(item, keys.size());
                    List<KQLParser.FieldContext> read = new ArrayList<>();
                    collect(e, KQLParser.FieldContext.class, read);
                    if (read.isEmpty()) {
                        constantKey = true;
                    }
                    keys.add(copy(e));
                    keyFields.add(e.field() != null && e.getChildCount() == 1 ? e.field() : null);
                    keyExprs.add(e);
                }
            }
            for (var h : having) {
                focus = h;
                noRawAggregate(h);
                noFieldsOutsideAgg(h, "a predicate on a measure also reads a column");
                for (var call : aggCalls(h)) {
                    use(call);
                }
            }
            focus = select;
            if (!any || uses.isEmpty()) {
                throw new Refusal("agg() was not found in a FETCH item or in the FILTER");
            }
            if (select.fetchClause() == null) {
                throw new Refusal("agg() needs a FETCH clause");
            }

            if (rollup && keys.isEmpty()) {
                throw new Refusal("ROLLUP needs at least one group key");
            }
            focus = select;
            prepare();
            boolean correlated = correlated();
            if (rooted && correlated) {
                throw new Refusal(
                        "rooted(): a sub-query that reads an alias of the query around it"
                                + " (correlated) is not supported");
            }
            // The layers are blocks in front of the query that holds the select; they cannot read
            // an alias of the query around it. A correlated select therefore stays where it is,
            // in the plain form, or is refused.
            direct = !rooted && (shortcuts || correlated) && !rollup && fanOutFree();
            if (!direct) {
                for (Layer l : layers.values()) {
                    if (l.keyless) {
                        focus = l.uses.get(0).call;
                        throw new Refusal(
                                "table '"
                                        + l.table.getName()
                                        + "' has no primary key, nor a unique key over NOT NULL columns"
                                        + " that the entity exposes: the rows its measures count have"
                                        + " no identity, which this query needs (a link that can"
                                        + " repeat the rows, an optional link, ROLLUP, or"
                                        + " measures of several tables). Without it only a query"
                                        + " whose links lead to one row of each table can read"
                                        + " them");
                    }
                }
            }
            if (correlated && !direct) {
                throw new Refusal(
                        "a sub-query that reads an alias of the query around it (correlated) is"
                                + " supported only where its measures need no layers: one table"
                                + " with measures, inner links to one row, no ROLLUP");
            }
            return new Rewritten(
                    build(items, keyOf, keys, rows, having), columns, List.of(), null, List.of());
        }

        /**
         * Whether the select reads an alias it does not declare itself: it is a sub-query that is
         * correlated to the select around it. Fields of selects nested in it are theirs.
         */
        private boolean correlated() {
            java.util.Set<String> declared = new java.util.HashSet<>();
            if (select.source().alias != null) {
                declared.add(select.source().alias.getText());
            }
            for (var link : select.link()) {
                if (link.source().alias != null) {
                    declared.add(link.source().alias.getText());
                }
            }
            List<KQLParser.FieldContext> fields = new ArrayList<>();
            fieldsOutsideSelects(select, true, fields);
            return fields.stream().anyMatch(f -> !declared.contains(f.alias.getText()));
        }

        private void fieldsOutsideSelects(
                ParseTree t, boolean root, List<KQLParser.FieldContext> out) {
            if (!root && t instanceof KQLParser.SelectContext) {
                return;
            }
            if (t instanceof KQLParser.FieldContext f) {
                out.add(f);
            }
            for (int i = 0; i < t.getChildCount(); i++) {
                fieldsOutsideSelects(t.getChild(i), false, out);
            }
        }

        // ----- the input -----

        private void sources() {
            List<KQLParser.SourceContext> all = new ArrayList<>();
            all.add(select.source());
            for (var link : select.link()) {
                // + (LEFT) and FULL pad the missing side with NULLs; CROSS pads nothing
                if (link.kind != null && link.kind.getType() != KQLParser.CROSS) {
                    outer = true;
                }
                all.add(link.source());
            }
            for (var s : all) {
                if (s.name != null) {
                    entityOfAlias.put(s.alias.getText(), s.name.getText());
                }
            }
        }

        // ----- agg calls -----

        private List<KQLParser.FunctionContext> aggCalls(ParseTree root) {
            List<KQLParser.FunctionContext> out = new ArrayList<>();
            collect(root, KQLParser.FunctionContext.class, out);
            out.removeIf(f -> !"agg".equals(f.func.getText()));
            return out;
        }

        /** An aggregate other than agg(), not a window function: sum(x), count(). */
        private boolean rawAggregate(ParseTree root) {
            List<KQLParser.FunctionContext> all = new ArrayList<>();
            collect(root, KQLParser.FunctionContext.class, all);
            return all.stream()
                    .anyMatch(
                            f ->
                                    !"agg".equals(f.func.getText())
                                            && isAggregate(f.func.getText())
                                            && f.window() == null);
        }

        /**
         * Next to agg() a plain aggregate would be evaluated over the rows of the rewriter's own
         * blocks, not over the rows of the query: refused, whether it reads a column or not.
         */
        private void noRawAggregate(ParserRuleContext root) {
            if (rawAggregate(root)) {
                throw new Refusal(
                        "a plain aggregate next to agg() is not supported: '" + text(root) + "'");
            }
        }

        private void noFieldsOutsideAgg(ParseTree root, String message) {
            if (fieldOutsideAgg(root)) {
                throw new Refusal(message + ": " + text((ParserRuleContext) root));
            }
        }

        private boolean fieldOutsideAgg(ParseTree t) {
            if (t instanceof KQLParser.FunctionContext f && "agg".equals(f.func.getText())) {
                return false;
            }
            if (t instanceof KQLParser.FieldContext) {
                return true;
            }
            for (int i = 0; i < t.getChildCount(); i++) {
                if (fieldOutsideAgg(t.getChild(i))) {
                    return true;
                }
            }
            return false;
        }

        private void use(KQLParser.FunctionContext call) {
            focus = call;
            if (call.window() != null) {
                throw new Refusal("agg() takes no OVER clause");
            }
            for (ParseTree p = call.getParent(); p != null && p != select; p = p.getParent()) {
                if (p instanceof KQLParser.SelectContext) {
                    throw new Refusal("agg() inside a sub-query is not supported yet");
                }
                if (p instanceof KQLParser.FunctionContext f
                        && !"agg".equals(f.func.getText())
                        // a windowed aggregate runs after the grouping, over the values of the
                        // groups: sum(agg(m)) OVER () is the total of the measure, not an
                        // aggregate of rows
                        && f.window() == null
                        && isAggregate(f.func.getText())) {
                    throw new Refusal("agg() inside the aggregate " + f.func.getText() + "()");
                }
            }
            if (call.argument().size() != 1
                    || call.argument(0).expression() == null
                    || call.argument(0).expression().field() == null
                    || call.argument(0).expression().getChildCount() != 1) {
                throw new Refusal(
                        "agg() takes one measure, written alias.name: '" + text(call) + "'");
            }
            KQLParser.FieldContext field = call.argument(0).expression().field();
            String alias = field.alias.getText();
            String name = field.name.getText();
            Measure m = lookup(alias, name);
            if (isDerived(m)) {
                derive(call, alias, name, m);
            } else {
                register(call, alias, name, m);
            }
        }

        private Measure lookup(String alias, String name) {
            String entityName = entityOfAlias.get(alias);
            if (entityName == null) {
                throw new Refusal("agg(" + alias + "." + name + "): unknown alias '" + alias + "'");
            }
            Entity entity =
                    model.getEntity(entityName)
                            .orElseThrow(() -> new Refusal("unknown entity '" + entityName + "'"));
            TableIdentifier tableName = Tables.identifier(entity);
            return Measures.find(measures, tableName, name)
                    .orElseThrow(
                            () ->
                                    new Refusal(
                                            "agg("
                                                    + alias
                                                    + "."
                                                    + name
                                                    + "): table '"
                                                    + Tables.text(tableName)
                                                    + "' has no measure '"
                                                    + name
                                                    + "'"));
        }

        private void register(
                KQLParser.FunctionContext call, String alias, String name, Measure measure) {
            String entityName = entityOfAlias.get(alias);
            Entity entity = model.getEntity(entityName).orElseThrow();
            TableIdentifier tableName = Tables.identifier(entity);
            Layer layer =
                    layers.computeIfAbsent(
                            alias, a -> new Layer(layers.size() + 1, a, entity, table(tableName)));
            uses.computeIfAbsent(
                    alias + "." + name,
                    k -> {
                        Use u = new Use(layer, measure, uses.size() + 1);
                        u.call = call;
                        layer.uses.add(u);
                        return u;
                    });
        }

        /** A measure whose expression reads measures: it holds agg() calls. */
        private boolean isDerived(Measure m) {
            return m.getExpression() != null && DERIVED.matcher(m.getExpression()).find();
        }

        /**
         * Registers the measures a derived measure reads. Each is written {@code entity.measure};
         * the entity must be in the query under exactly one alias, which is the one it is read
         * through. A derived measure reading a derived measure is not supported.
         */
        private void derive(KQLParser.FunctionContext call, String alias, String name, Measure m) {
            String where = "measure '" + name + "': ";
            KQLParser.QueryContext q = parse("FIND t x FETCH " + m.getExpression());
            var sel = q.set() == null ? null : q.set().select();
            if (sel == null
                    || sel.fetchClause() == null
                    || sel.fetchClause().fetchItem().size() != 1
                    || !sel.link().isEmpty()) {
                throw new Refusal(where + "the expression is not one expression");
            }
            var e = sel.fetchClause().fetchItem(0).expression();
            if (fieldOutsideAgg(e) || rawAggregate(e)) {
                throw new Refusal(where + "a derived measure reads measures only, through agg()");
            }
            Map<KQLParser.FunctionContext, Use> leaves = new LinkedHashMap<>();
            for (var inner : aggCalls(e)) {
                var arg = inner.argument();
                if (arg.size() != 1
                        || arg.get(0).expression() == null
                        || arg.get(0).expression().field() == null
                        || arg.get(0).expression().getChildCount() != 1) {
                    throw new Refusal(where + "agg() takes one measure, written entity.name");
                }
                var f = arg.get(0).expression().field();
                String entity = f.alias.getText();
                List<String> aliases =
                        entityOfAlias.entrySet().stream()
                                .filter(en -> entity.equals(en.getValue()))
                                .map(Map.Entry::getKey)
                                .toList();
                // the measure is read through this alias: its own entity is bound to it, even when
                // the query has the entity twice (a self-join)
                if (entity.equals(entityOfAlias.get(alias))) {
                    aliases = List.of(alias);
                }
                if (aliases.size() != 1) {
                    throw new Refusal(
                            where
                                    + "it reads "
                                    + entity
                                    + "."
                                    + f.name.getText()
                                    + ", and the query has "
                                    + (aliases.isEmpty() ? "no" : "several")
                                    + " alias of '"
                                    + entity
                                    + "': a derived measure needs one source of each table it"
                                    + " reads in the query that evaluates it; when the measure"
                                    + " comes through a block, the block must read '"
                                    + entity
                                    + "' too");
                }
                Measure leaf = lookup(aliases.get(0), f.name.getText());
                if (isDerived(leaf)) {
                    throw new Refusal(where + "a derived measure cannot read a derived measure");
                }
                register(call, aliases.get(0), f.name.getText(), leaf);
                leaves.put(inner, uses.get(aliases.get(0) + "." + f.name.getText()));
            }
            derived.put(alias + "." + name, new Derived(m, e, q, leaves));
        }

        private Table table(TableIdentifier name) {
            return schema.getTables().stream()
                    .filter(t -> name.equals(Tables.identifier(t)))
                    .findFirst()
                    .orElseThrow(
                            () ->
                                    new Refusal(
                                            "the catalog has no table '"
                                                    + Tables.text(name)
                                                    + "'"));
        }

        // ----- measures -> layers -----

        private void prepare() {
            for (Layer layer : layers.values()) {
                focus = layer.uses.isEmpty() ? select : layer.uses.get(0).call;
                // The identity of a row: the primary key, else a unique key over NOT NULL columns
                // (core's Tables.identifying), the first whose columns the entity exposes. Without
                // one the table is read in the plain form only: that has no DISTINCT of the
                // identity, and the layers refuse it (see run0()).
                for (List<String> key : Tables.identifying(layer.table)) {
                    try {
                        List<String> names = new ArrayList<>();
                        for (String column : key) {
                            names.add(attribute(layer, column).getName());
                        }
                        layer.identity.addAll(names);
                        break;
                    } catch (Refusal notExposed) {
                        // try the next key
                    }
                }
                layer.keyless = layer.identity.isEmpty();
                for (Use u : layer.uses) {
                    join(layer, u);
                    KQLParser.ExpressionContext e = parsed(u.measure);
                    u.expression = expression(layer, u, e, false);
                    u.direct = expression(layer, u, e, true);
                }
            }
        }

        private Attribute attribute(Layer layer, String column) {
            return layer.entity.getAttributes().stream()
                    .filter(a -> column.equals(a.getColumn() != null ? a.getColumn() : a.getName()))
                    .findFirst()
                    .orElseThrow(
                            () ->
                                    new Refusal(
                                            "column '"
                                                    + column
                                                    + "' of table '"
                                                    + layer.table.getName()
                                                    + "' is not an attribute of entity '"
                                                    + layer.entity.getName()
                                                    + "'"));
        }

        /** Sets up the tables a measure joins in its layer; each must lead to one row. */
        private void join(Layer layer, Use u) {
            if (u.measure.getJoins() == null) {
                return;
            }
            for (var j : u.measure.getJoins()) {
                String where =
                        "measure '" + u.measure.getName() + "': join '" + j.getAlias() + "': ";
                Entity entity =
                        model.getEntity(j.getEntity())
                                .orElseThrow(
                                        () ->
                                                new Refusal(
                                                        where
                                                                + "unknown entity '"
                                                                + j.getEntity()
                                                                + "'"));
                Table table = table(Tables.identifier(entity));
                // the table it starts from: the measure's own, or the one of an earlier join
                String fromAlias = layer.alias;
                Table fromTable = layer.table;
                if (j.getFrom() != null) {
                    Joined parent = u.joins.get(j.getFrom());
                    if (parent == null) {
                        throw new Refusal(
                                where
                                        + "it starts from '"
                                        + j.getFrom()
                                        + "', which is not an earlier join of the measure");
                    }
                    fromAlias = parent.alias();
                    fromTable = parent.table();
                }
                if (!toOneTables(Tables.identifier(fromTable), Tables.identifier(table))) {
                    throw new Refusal(
                            where
                                    + "'"
                                    + fromTable.getName()
                                    + "' does not lead to one row of '"
                                    + table.getName()
                                    + "': a measure joins only tables its rows meet once");
                }
                String start = fromAlias;
                String key = start + " " + j.getVia() + " " + j.getEntity();
                Joined joined =
                        layer.joined.computeIfAbsent(
                                key,
                                k ->
                                        new Joined(
                                                prefix
                                                        + "aggj"
                                                        + layer.n
                                                        + "_"
                                                        + (layer.joined.size() + 1),
                                                entity,
                                                table,
                                                j.getVia(),
                                                start));
                u.joins.put(j.getAlias(), joined);
            }
        }

        private String joinedColumn(Joined j, String attribute) {
            return j.entity().getAttributes().stream()
                    .filter(a -> attribute.equals(a.getName()))
                    .findFirst()
                    .map(a -> a.getName())
                    .orElseThrow(
                            () ->
                                    new Refusal(
                                            "'"
                                                    + attribute
                                                    + "' is not an attribute of entity '"
                                                    + j.entity().getName()
                                                    + "'"));
        }

        private KQLParser.ExpressionContext parsed(Measure m) {
            String where = "measure '" + m.getName() + "': ";
            KQLParser.QueryContext q;
            try {
                q = parse("FIND t x FETCH " + m.getExpression());
            } catch (Refusal r) {
                throw new Refusal(where + r.getMessage());
            }
            var select = q.set() == null ? null : q.set().select();
            if (select == null
                    || select.fetchClause() == null
                    || select.fetchClause().fetchItem().size() != 1
                    || select.filterClause() != null
                    || select.limitClause() != null
                    || !select.link().isEmpty()) {
                throw new Refusal(where + "the expression is not one expression");
            }
            var e = select.fetchClause().fetchItem(0).expression();
            List<KQLParser.FieldContext> fields = new ArrayList<>();
            collect(e, KQLParser.FieldContext.class, fields);
            java.util.Set<String> declared = new java.util.HashSet<>();
            if (m.getJoins() != null) {
                m.getJoins().forEach(j -> declared.add(j.getAlias()));
            }
            for (var f : fields) {
                if (!declared.contains(f.alias.getText())) {
                    throw new Refusal(
                            where
                                    + "write bare column names; alias.name only for a table the"
                                    + " measure joins");
                }
            }
            if (!aggCalls(e).isEmpty()) {
                throw new Refusal(where + "a measure cannot read another measure");
            }
            List<KQLParser.FunctionContext> fns = new ArrayList<>();
            collect(e, KQLParser.FunctionContext.class, fns);
            if (fns.stream().noneMatch(f -> isAggregate(f.func.getText()))) {
                throw new Refusal(where + "the expression has no aggregate function");
            }
            return e;
        }

        /** The measure expression with its bare column names replaced by columns of the layer. */
        private String expression(
                Layer layer, Use use, KQLParser.ExpressionContext e, boolean direct) {
            // The pieces of the text to replace: a bare column name becomes a column of the layer;
            // with an optional link in the query, count() becomes the count of the identity, so
            // that
            // the NULL-padded row of the layer (its identity is NULL) is not counted.
            record Piece(int from, int to, String with) {}
            List<Piece> pieces = new ArrayList<>();
            int base = e.start.getStartIndex();
            List<KQLParser.ParamContext> params = new ArrayList<>();
            collect(e, KQLParser.ParamContext.class, params);
            for (var p : params) {
                String name = attribute(layer, p.getText()).getName();
                pieces.add(
                        new Piece(
                                p.start.getStartIndex() - base,
                                p.stop.getStopIndex() - base + 1,
                                direct ? layer.alias + "." + name : "x." + layer.arg(name)));
            }
            List<KQLParser.FieldContext> fields = new ArrayList<>();
            collect(e, KQLParser.FieldContext.class, fields);
            for (var f : fields) {
                Joined j = use.joins.get(f.alias.getText());
                String column = joinedColumn(j, f.name.getText());
                pieces.add(
                        new Piece(
                                f.start.getStartIndex() - base,
                                f.stop.getStopIndex() - base + 1,
                                direct
                                        ? j.alias() + "." + column
                                        : "x." + layer.arg(j.alias() + "." + column)));
            }
            if (outer && !direct) {
                List<KQLParser.FunctionContext> fns = new ArrayList<>();
                collect(e, KQLParser.FunctionContext.class, fns);
                for (var f : fns) {
                    // core's count with no argument is COUNT(*), all rows (AggregateFunctions, the
                    // optional argument of count; no other aggregate has one). The NULL-padded row
                    // of an optional link is one of them, so count the identity, which it does not
                    // have: core's own count(alias) does the same, with the first key column.
                    if ("count".equals(f.func.getText()) && f.argument().isEmpty()) {
                        pieces.add(
                                new Piece(
                                        f.start.getStartIndex() - base,
                                        f.stop.getStopIndex() - base + 1,
                                        "count(x.i1)"));
                    }
                }
            }
            pieces.sort(Comparator.comparingInt(Piece::from));
            String src = text(e);
            StringBuilder sb = new StringBuilder();
            int at = 0;
            for (var p : pieces) {
                sb.append(src, at, p.from()).append(p.with());
                at = p.to();
            }
            sb.append(src.substring(at));
            // in the middle of the user's own expression (agg(a) * 2): keep the measure in one
            // piece
            boolean call = e.function() != null && e.getChildCount() == 1;
            return direct && !call ? "(" + sb + ")" : sb.toString();
        }

        /**
         * Whether the rows of the measure's table are each counted once by the plain query, so that
         * the layers (the distinct layer, the aggregate block, the outer regrouping) add nothing
         * and the query can aggregate the joined rows directly.
         *
         * <p>That holds when there is one table with measures, only inner links, and every link,
         * walked away from that table, leads to <em>one</em> row of the other table: the columns it
         * compares on the other side are that table's whole primary key. A row of the measure's
         * table then meets at most one row of each other table, whatever the query filters or
         * groups by. Anything this cannot show (an explicit column list, a link that is a range
         * join, a self-join, a relation that is not on the other side's primary key, an alias that
         * is not an entity) leaves the layers in place: the plain form is an optimisation, never a
         * different meaning.
         */
        private boolean fanOutFree() {
            if (layers.size() != 1 || outer || constantKey) {
                return false;
            }
            String home = layers.values().iterator().next().alias;
            record Edge(String from, String to) {}
            List<Edge> edges = new ArrayList<>();
            String previous =
                    select.source().alias == null ? null : select.source().alias.getText();
            for (var link : select.link()) {
                if (link.kind != null || link.source().alias == null || previous == null) {
                    return false; // CROSS, FULL, + (outer is set for the last two, CROSS here)
                }
                var j = link.join();
                if (j != null && j.VIA() == null) {
                    return false; // columns written out: the relation is not the catalog's
                }
                String to = link.source().alias.getText();
                edges.add(new Edge(link.from != null ? link.from.getText() : previous, to));
                previous = to;
            }
            if (!entityOfAlias.containsKey(home)) {
                return false;
            }
            // walk the tree from the home alias; every alias is reached once, by one link
            java.util.Set<String> seen = new java.util.HashSet<>(List.of(home));
            List<Edge> todo = new ArrayList<>(edges);
            boolean progress = true;
            while (!todo.isEmpty() && progress) {
                progress = false;
                for (var it = todo.iterator(); it.hasNext(); ) {
                    Edge ed = it.next();
                    boolean forward = seen.contains(ed.from()) && !seen.contains(ed.to());
                    boolean backward = seen.contains(ed.to()) && !seen.contains(ed.from());
                    if (!forward && !backward) {
                        continue;
                    }
                    String near = forward ? ed.from() : ed.to();
                    String far = forward ? ed.to() : ed.from();
                    if (!toOne(near, far)) {
                        return false;
                    }
                    seen.add(far);
                    it.remove();
                    progress = true;
                }
            }
            return todo.isEmpty() && seen.size() == entityOfAlias.size();
        }

        private TableIdentifier tableOfAlias(String alias) {
            String entityName = entityOfAlias.get(alias);
            if (entityName == null) {
                return null;
            }
            return model.getEntities().stream()
                    .filter(en -> entityName.equalsIgnoreCase(en.getName()))
                    .findFirst()
                    .map(Tables::identifier)
                    .orElse(null);
        }

        /**
         * Whether a row of alias {@code near} meets at most one row of alias {@code far}, over
         * whichever relation the query's link may mean: every relation between the two tables must
         * say so, because which of them the link picks is not decided here.
         */
        private boolean toOne(String near, String far) {
            return toOneTables(tableOfAlias(near), tableOfAlias(far));
        }

        /** The same table, names and qualifier parts compared without case. */
        private static boolean sameTable(TableIdentifier a, TableIdentifier b) {
            if (!a.name().equalsIgnoreCase(b.name())
                    || a.qualifier().size() != b.qualifier().size()) {
                return false;
            }
            for (int i = 0; i < a.qualifier().size(); i++) {
                if (!a.qualifier().get(i).equalsIgnoreCase(b.qualifier().get(i))) {
                    return false;
                }
            }
            return true;
        }

        private boolean toOneTables(TableIdentifier a, TableIdentifier b) {
            if (a == null || b == null || sameTable(a, b)) {
                return false;
            }
            Table target = null;
            for (Table t : schema.getTables()) {
                if (sameTable(b, Tables.identifier(t))) {
                    target = t;
                }
            }
            if (target == null) {
                return false;
            }
            boolean found = false;
            for (var r : schema.getRelations()) {
                boolean ab =
                        sameTable(a, Tables.startIdentifier(r))
                                && sameTable(b, Tables.endIdentifier(r));
                boolean ba =
                        sameTable(b, Tables.startIdentifier(r))
                                && sameTable(a, Tables.endIdentifier(r));
                if (!ab && !ba) {
                    continue;
                }
                found = true;
                if (r.getCondition() != null) {
                    return false; // a range join: any number of rows
                }
                // the columns on the far side must be the whole primary key; a symmetric relation
                // can be read both ways, so both sides must be
                if (ab && !Tables.isKey(target, r.getEndColumns())) {
                    return false;
                }
                if ((ba || r.isSymmetric()) && !Tables.isKey(target, r.getStartColumns())) {
                    return false;
                }
            }
            return found;
        }

        /**
         * What a layer contributes to a group it has no rows for, in the domains of {@link
         * #rooted}: the measure over no rows, its own expression evaluated by the database on an
         * empty copy of its layer. That is 0 for a count and NULL for a sum, and whatever else the
         * expression makes of it ({@code coalesce} around a sum, a ratio of both), with no
         * knowledge of which aggregate functions there are and no type to write down. The domains
         * of the layers differ there, so this can be the result. In the shared domain every layer
         * has every group, the merge overwrites the padding, and {@link #nullOf} gives it.
         */
        private String emptyOf(Use u) {
            return anchor(
                    u.call,
                    "(FIND "
                            + prefix
                            + "aggd"
                            + u.layer.n
                            + " x FILTER FALSE FETCH "
                            + u.expression
                            + ")");
        }

        /**
         * A NULL of the type of the measure, to pad a union of the shared domain: the family of its
         * concept, else the type core derives for its expression (see {@link #typeOf}). Never a
         * guess from the name of a function.
         */
        private String nullOf(Layer layer, Use u) {
            focus = u.call;
            Concept c = u.measure.getConcept();
            if (c == null && u.measure.getConceptRef() != null) {
                c = concepts.concept(u.measure.getConceptRef());
            }
            String family = c == null ? null : c.getTypeFamily();
            if (family == null) {
                try {
                    family =
                            typeOf(layer.entity.getName(), u.measure.getName())
                                    .getTypeFamily()
                                    .name();
                } catch (IllegalArgumentException cannot) {
                    throw new Refusal(
                            "the type of measure '"
                                    + layer.table.getName()
                                    + "."
                                    + u.measure.getName()
                                    + "' could not be derived, and it has no concept: its type is"
                                    + " needed to pad the union ("
                                    + cannot.getMessage()
                                    + ")");
                }
            }
            return typedNull(family, "measure '" + u.measure.getName() + "'");
        }

        /** A NULL of the type of a column family, for padding a union. */
        private String typedNull(String family, String what) {
            return switch (family) {
                case "INTEGER", "SMALLINT", "BIGINT" -> "to_integer(NULL)";
                case "DECIMAL" -> "to_decimal(NULL, 18, 4)";
                case "FLOAT", "DOUBLE" -> "to_float(NULL)";
                case "TEXT" -> "to_text(to_integer(NULL))";
                case "DATE" -> "to_date(NULL)";
                case "TIMESTAMP" -> "to_timestamp(NULL)";
                case "BOOLEAN" -> "to_boolean(NULL)";
                default ->
                        throw new Refusal(
                                what
                                        + " has the type family "
                                        + family
                                        + ", which the union cannot be padded for yet");
            };
        }

        /**
         * The type family of a group key that is an expression: the transpiler's own answer for
         * {@code FIND <the graph of the query> FETCH <the key>}, so the padding of a total row has
         * the type the key has.
         */
        private String familyOfKey(KQLParser.ExpressionContext e) {
            ParserRuleContext last =
                    select.link().isEmpty()
                            ? select.source()
                            : select.link(select.link().size() - 1);
            String graph =
                    select.start
                            .getInputStream()
                            .getText(
                                    Interval.of(
                                            select.start.getStartIndex(),
                                            last.stop.getStopIndex()));
            String probe = graph + " FETCH " + text(e) + " x";
            try {
                var type =
                        new ai.koryki.kql.KQLTranspiler(
                                        probe,
                                        new ai.koryki.iql.LinkResolver(
                                                java.util.Locale.ENGLISH, schema, model, true),
                                        functions)
                                .infos(ai.koryki.kql.HeaderInfo::new).stream()
                                        .findFirst()
                                        .map(ai.koryki.kql.HeaderInfo::getTypeDescriptor)
                                        .orElse(null);
                if (type == null || type.getTypeFamily() == null) {
                    throw new Refusal("the type of group key " + text(e) + " could not be derived");
                }
                return switch (type.getTypeFamily().name()) {
                    case "SMALLINT", "BIGINT" -> "INTEGER";
                    case "DOUBLE" -> "FLOAT";
                    default -> type.getTypeFamily().name();
                };
            } catch (Refusal r) {
                throw r;
            } catch (RuntimeException ex) {
                throw new Refusal(
                        "the type of group key "
                                + text(e)
                                + " could not be derived: "
                                + firstLine(ex.getMessage()));
            }
        }

        /** The NULL that stands in for group key {@code i} on the rows of a rolled-up total. */
        private String keyNull(int i) {
            KQLParser.FieldContext f = keyFields.get(i);
            focus = f != null ? f : select.fetchClause();
            if (f == null) {
                // an expression: its type is what the query gives it, asked of the transpiler
                KQLParser.ExpressionContext e = keyExprs.get(i);
                focus = e;
                return typedNull(familyOfKey(e), "group key " + text(e));
            }
            String entityName = entityOfAlias.get(f.alias.getText());
            Entity entity =
                    model.getEntity(entityName)
                            .orElseThrow(() -> new Refusal("unknown entity '" + entityName + "'"));
            TableIdentifier tableName = Tables.identifier(entity);
            Attribute a =
                    entity.getAttributes().stream()
                            .filter(x -> f.name.getText().equals(x.getName()))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new Refusal(
                                                    "unknown attribute '"
                                                            + text(f)
                                                            + "' as a key"));
            String column = a.getColumn() != null ? a.getColumn() : a.getName();
            Column c =
                    table(tableName).getColumns().stream()
                            .filter(x -> column.equals(x.getName()))
                            .findFirst()
                            .orElseThrow(() -> new Refusal("unknown column of key " + text(f)));
            String family = c.getConcept() == null ? null : c.getConcept().getTypeFamily();
            if (family == null) {
                throw new Refusal("group key " + text(f) + " has no type family for ROLLUP");
            }
            return typedNull(family, "group key " + text(f));
        }

        // ----- the output -----

        private String build(
                List<KQLParser.FetchItemContext> items,
                Map<KQLParser.FetchItemContext, Integer> keyOf,
                List<String> keys,
                List<String> rows,
                List<KQLParser.Logical_expressionContext> having) {
            if (direct) {
                return buildDirect(items, keyOf, rows, having);
            }
            StringBuilder sb = new StringBuilder("WITH\n");
            String graph = rooted ? null : graph();
            String filter = rows.isEmpty() ? "" : "\n FILTER " + String.join(" AND ", rows);

            List<Layer> ls = new ArrayList<>(layers.values());
            List<String> blocks = new ArrayList<>();
            for (Layer l : ls) {
                String layerGraph = graph;
                String layerFilter = filter;
                if (rooted) {
                    Domain domain = domainOf(l, rows);
                    layerGraph = domain.graph();
                    layerFilter = domain.filter();
                }
                StringBuilder d = new StringBuilder();
                d.append(prefix).append("aggd").append(l.n).append(" AS (\n ").append(layerGraph);
                for (Joined j : l.joined.values()) {
                    d.append(", ")
                            .append(j.from())
                            .append(" VIA ")
                            .append(j.via())
                            .append(" + ")
                            .append(j.entity().getName())
                            .append(" ")
                            .append(j.alias());
                }
                d.append(layerFilter);
                d.append("\n FETCH DISTINCT ");
                List<String> cols = new ArrayList<>();
                for (int i = 0; i < l.identity.size(); i++) {
                    cols.add(l.alias + "." + l.identity.get(i) + " i" + (i + 1));
                }
                for (int i = 0; i < keys.size(); i++) {
                    cols.add(keys.get(i) + " k" + (i + 1));
                }
                l.args.forEach(
                        (attr, c) ->
                                cols.add(
                                        (attr.contains(".") ? attr : l.alias + "." + attr)
                                                + " "
                                                + c));
                d.append(String.join(", ", cols)).append(")");
                blocks.add(d.toString());

                // One aggregate block per grouping set: all the keys, then one fewer, ... none
                // (ROLLUP); without ROLLUP just the one set of all keys.
                for (int j = keys.size(); j >= (rollup ? 0 : keys.size()); j--) {
                    List<String> m = new ArrayList<>();
                    for (int i = 0; i < j; i++) {
                        m.add("x.k" + (i + 1) + " k" + (i + 1));
                    }
                    for (Use u : l.uses) {
                        m.add(anchor(u.call, u.expression + " " + u.column()));
                    }
                    blocks.add(
                            prefix
                                    + "aggm"
                                    + l.n
                                    + (rollup ? "s" + j : "")
                                    + " AS (FIND "
                                    + prefix
                                    + "aggd"
                                    + l.n
                                    + " x FETCH "
                                    + String.join(", ", m)
                                    + ")");
                }
            }

            String source;
            if (ls.size() == 1 && !rollup) {
                source = prefix + "aggm1";
            } else {
                List<String> branches = new ArrayList<>();
                for (int j = keys.size(); j >= (rollup ? 0 : keys.size()); j--) {
                    for (Layer l : ls) {
                        List<String> cols = new ArrayList<>();
                        if (rollup) {
                            // which grouping set: keeps a total apart from a group whose key is
                            // NULL
                            cols.add(j + " g");
                        }
                        for (int i = 0; i < keys.size(); i++) {
                            cols.add((i < j ? "a.k" + (i + 1) : keyNull(i)) + " k" + (i + 1));
                        }
                        for (Use u : uses.values()) {
                            cols.add(
                                    (u.layer == l
                                                    ? "a." + u.column()
                                                    : rooted ? emptyOf(u) : nullOf(u.layer, u))
                                            + " "
                                            + u.column());
                        }
                        branches.add(
                                "FIND "
                                        + prefix
                                        + "aggm"
                                        + l.n
                                        + (rollup ? "s" + j : "")
                                        + " a FETCH "
                                        + String.join(", ", cols));
                    }
                }
                blocks.add(prefix + "aggu AS (" + String.join("\n UNIONALL\n ", branches) + ")");
                source = prefix + "aggu";
            }
            if (rollup) {
                // One row per grouping set and key; the set number is dropped in the query below.
                List<String> cols = new ArrayList<>();
                cols.add("t.g g");
                for (int i = 0; i < keys.size(); i++) {
                    cols.add("t.k" + (i + 1) + " k" + (i + 1));
                }
                for (Use u : uses.values()) {
                    cols.add("max(t." + u.column() + ") " + u.column());
                }
                blocks.add(
                        prefix
                                + "aggr AS (FIND "
                                + prefix
                                + "aggu t FETCH "
                                + String.join(", ", cols)
                                + ")");
                source = prefix + "aggr";
            }
            sb.append(String.join(",\n", blocks)).append("\n");
            this.blocks = blocks;
            int cut = sb.length();

            sb.append("FIND ").append(source).append(rollup ? " r" : " t");
            if (!having.isEmpty()) {
                List<String> h = new ArrayList<>();
                for (var part : having) {
                    String text = replaceAggs(part);
                    h.add(part.unary_logical_expression() != null ? text : "(" + text + ")");
                }
                sb.append("\n FILTER ").append(String.join(" AND ", h));
            }
            List<String> out = new ArrayList<>();
            for (var item : items) {
                out.add(outerItem(item, keyOf));
            }
            sb.append("\n FETCH ")
                    .append(distinct ? "DISTINCT " : "")
                    .append(String.join(", ", out));
            if (select.limitClause() != null) {
                sb.append("\n ").append(copy(select.limitClause()));
            }
            this.finalQuery = sb.substring(cut);
            return sb.toString();
        }

        /**
         * The query without layers: the user's own graph, the measures written out as aggregates.
         */
        private String buildDirect(
                List<KQLParser.FetchItemContext> items,
                Map<KQLParser.FetchItemContext, Integer> keyOf,
                List<String> rows,
                List<KQLParser.Logical_expressionContext> having) {
            StringBuilder sb = new StringBuilder(graph());
            // the tables a measure joins: each leads to one row (checked in join()), and a LEFT
            // link keeps the row when it has no partner, so no row is added or lost
            for (Layer l : layers.values()) {
                for (Joined j : l.joined.values()) {
                    sb.append(", ")
                            .append(j.from())
                            .append(" VIA ")
                            .append(j.via())
                            .append(" + ")
                            .append(j.entity().getName())
                            .append(" ")
                            .append(j.alias());
                }
            }
            List<String> conditions = new ArrayList<>(rows);
            for (var part : having) {
                String text = replaceAggs(part);
                conditions.add(part.unary_logical_expression() != null ? text : "(" + text + ")");
            }
            if (!conditions.isEmpty()) {
                sb.append("\n FILTER ").append(String.join(" AND ", conditions));
            }
            List<String> out = new ArrayList<>();
            for (var item : items) {
                out.add(outerItem(item, keyOf));
            }
            sb.append("\n FETCH ")
                    .append(distinct ? "DISTINCT " : "")
                    .append(String.join(", ", out));
            if (select.limitClause() != null) {
                sb.append("\n ").append(copy(select.limitClause()));
            }
            this.blocks = List.of();
            this.finalQuery = sb.toString();
            return finalQuery;
        }

        // ----- rooted(): a domain of its own for every measure -----

        /** The source graph and the row filter of one layer. */
        private record Domain(String graph, String filter) {}

        /** A link of the query: {@code to} is joined to {@code from}. */
        private record Edge(String from, String to, KQLParser.LinkContext link) {}

        private List<Edge> edges;

        private List<Edge> edges() {
            if (edges != null) {
                return edges;
            }
            List<Edge> list = new ArrayList<>();
            String previous =
                    select.source().alias == null ? null : select.source().alias.getText();
            if (select.source().name == null) {
                throw new Refusal("rooted(): a source that is not an entity is not supported");
            }
            for (var link : select.link()) {
                focus = link;
                if (link.kind != null && link.kind.getType() != KQLParser.PLUS) {
                    throw new Refusal(
                            "rooted(): a "
                                    + link.kind.getText()
                                    + " link is not supported: how rows without a partner are"
                                    + " treated is said by the directions, not by the link");
                }
                if (link.join() != null && link.join().crit == null) {
                    throw new Refusal(
                            "rooted(): a link with its columns written out has no relationship"
                                    + " to take a direction from; name it with VIA");
                }
                if (link.source().name == null) {
                    throw new Refusal("rooted(): a source that is not an entity is not supported");
                }
                String to = link.source().alias.getText();
                list.add(new Edge(link.from != null ? link.from.getText() : previous, to, link));
                previous = to;
            }
            focus = select;
            edges = list;
            return list;
        }

        /**
         * The relations an edge may follow: those between its two tables, narrowed to the ones the
         * link names where the query says {@code VIA}.
         */
        private List<ai.koryki.catalog.schema.Relation> relationsOf(Edge e) {
            TableIdentifier a = tableOfAlias(e.from());
            TableIdentifier b = tableOfAlias(e.to());
            List<ai.koryki.catalog.schema.Relation> between = new ArrayList<>();
            for (var r : schema.getRelations()) {
                boolean ab =
                        sameTable(a, Tables.startIdentifier(r))
                                && sameTable(b, Tables.endIdentifier(r));
                boolean ba =
                        sameTable(b, Tables.startIdentifier(r))
                                && sameTable(a, Tables.endIdentifier(r));
                if (ab || ba) {
                    between.add(r);
                }
            }
            String named = e.link().join() == null ? null : e.link().join().crit.getText();
            if (named != null) {
                List<String> names = new ArrayList<>();
                for (var l : model.getLinks()) {
                    if (named.equalsIgnoreCase(l.getName()) && l.getRelations() != null) {
                        names.addAll(l.getRelations());
                    }
                }
                List<ai.koryki.catalog.schema.Relation> chosen =
                        between.stream()
                                .filter(
                                        r ->
                                                names.stream()
                                                        .anyMatch(
                                                                n ->
                                                                        n.equalsIgnoreCase(
                                                                                r.getName())))
                                .toList();
                if (!chosen.isEmpty()) {
                    between = new ArrayList<>(chosen);
                }
            }
            if (between.isEmpty()) {
                focus = e.link();
                throw new Refusal(
                        "rooted(): no relationship between '"
                                + entityOfAlias.get(e.from())
                                + "' and '"
                                + entityOfAlias.get(e.to())
                                + "'");
            }
            return between;
        }

        /**
         * Whether a filter on {@code far} reaches the rows of {@code near} over the edge. Where the
         * link could follow several relations the answer must be the same for all of them: which
         * one the link means is not decided here.
         */
        private boolean flows(Edge e, String near, String far) {
            Boolean answer = null;
            for (var r : relationsOf(e)) {
                boolean flows = flows(e, r, near, far);
                if (answer != null && answer != flows) {
                    focus = e.link();
                    throw new Refusal(
                            "rooted(): more than one relationship between '"
                                    + entityOfAlias.get(e.from())
                                    + "' and '"
                                    + entityOfAlias.get(e.to())
                                    + "' with different directions; name the link with VIA");
                }
                answer = flows;
            }
            return answer;
        }

        private boolean flows(
                Edge e, ai.koryki.catalog.schema.Relation r, String near, String far) {
            FilterDirection d =
                    r.getName() == null
                            ? null
                            : directions.get(r.getName().toLowerCase(java.util.Locale.ROOT));
            if (d == null || d == FilterDirection.BOTH) {
                return true;
            }
            if (d == FilterDirection.NONE) {
                return false;
            }
            boolean farIsStart = sameTable(tableOfAlias(far), Tables.startIdentifier(r));
            boolean nearIsStart = sameTable(tableOfAlias(near), Tables.startIdentifier(r));
            if (farIsStart && nearIsStart) {
                focus = e.link();
                throw new Refusal(
                        "rooted(): the direction "
                                + d
                                + " of a relationship from a table to itself ('"
                                + r.getName()
                                + "') has no meaning here: use BOTH or NONE");
            }
            return d == FilterDirection.FROM_TO ? farIsStart : !farIsStart;
        }

        private static java.util.Set<String> aliasesOf(ParseTree t) {
            List<KQLParser.FieldContext> fields = new ArrayList<>();
            collect(t, KQLParser.FieldContext.class, fields);
            java.util.Set<String> out = new java.util.LinkedHashSet<>();
            fields.forEach(f -> out.add(f.alias.getText()));
            return out;
        }

        /**
         * The layer of one measure, rooted at its own table. The graph is the measure's source,
         * then the links on the way to every other table its keys and filters read, away from the
         * measure; a table the keys read that no filter can come from is joined optionally, one a
         * filter restricts through is joined with an inner link, and one the keys read that cannot
         * be reached is crossed in. A filter that cannot reach the measure is left out.
         */
        private Domain domainOf(Layer l, List<String> rows) {
            String home = l.alias;
            focus = select;
            // the tree of the query, walked from the measure's alias
            Map<String, List<Edge>> next = new LinkedHashMap<>();
            for (Edge e : edges()) {
                next.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e);
                next.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e);
            }
            Map<String, Edge> via = new LinkedHashMap<>();
            Map<String, String> parent = new LinkedHashMap<>();
            List<String> order = new ArrayList<>(List.of(home));
            for (int i = 0; i < order.size(); i++) {
                String at = order.get(i);
                for (Edge e : next.getOrDefault(at, List.of())) {
                    String other = e.from().equals(at) ? e.to() : e.from();
                    if (!other.equals(home) && !parent.containsKey(other)) {
                        parent.put(other, at);
                        via.put(other, e);
                        order.add(other);
                    }
                }
            }
            // the aliases on the way from the measure to an alias, the alias last
            java.util.function.Function<String, List<String>> path =
                    x -> {
                        List<String> p = new ArrayList<>();
                        for (String at = x; !at.equals(home); at = parent.get(at)) {
                            p.add(0, at);
                        }
                        return p;
                    };
            java.util.function.Predicate<String> reaches =
                    x -> {
                        if (!parent.containsKey(x)) {
                            throw new Refusal(
                                    "rooted(): '"
                                            + x
                                            + "' is not linked to '"
                                            + home
                                            + "' in this query");
                        }
                        for (String a : path.apply(x)) {
                            if (!flows(via.get(a), parent.get(a), a)) {
                                return false;
                            }
                        }
                        return true;
                    };

            // the filters that reach this measure, and the aliases they restrict through
            List<String> applied = new ArrayList<>();
            java.util.Set<String> inner = new java.util.LinkedHashSet<>();
            for (int i = 0; i < rowParts.size(); i++) {
                if (aliasesOf(rowParts.get(i)).size() > 1) {
                    focus = rowParts.get(i);
                    throw new Refusal(
                            "rooted(): a filter that reads more than one table ("
                                    + String.join(", ", aliasesOf(rowParts.get(i)))
                                    + ") cannot be placed in the domain of a measure: write it as"
                                    + " one filter for each table");
                }
                boolean reachesHome = true;
                for (String x : aliasesOf(rowParts.get(i))) {
                    if (!x.equals(home) && !reaches.test(x)) {
                        reachesHome = false;
                    }
                }
                if (reachesHome) {
                    applied.add(rows.get(i));
                    for (String x : aliasesOf(rowParts.get(i))) {
                        if (!x.equals(home)) {
                            inner.addAll(path.apply(x));
                        }
                    }
                }
            }
            // the aliases the keys read: joined from the measure, or crossed in
            java.util.Set<String> optional = new java.util.LinkedHashSet<>();
            java.util.Set<String> crossed = new java.util.LinkedHashSet<>();
            for (var e : keyExprs) {
                for (String x : aliasesOf(e)) {
                    if (x.equals(home)) {
                        continue;
                    }
                    if (reaches.test(x)) {
                        optional.addAll(path.apply(x));
                    } else {
                        crossed.add(x);
                    }
                }
            }

            StringBuilder g =
                    new StringBuilder("FIND ")
                            .append(entityOfAlias.get(home))
                            .append(" ")
                            .append(home);
            for (String a : order) {
                if (a.equals(home) || !(inner.contains(a) || optional.contains(a))) {
                    continue;
                }
                Edge e = via.get(a);
                g.append(", ")
                        .append(parent.get(a))
                        .append(
                                e.link().join() == null
                                        ? ""
                                        : " VIA " + e.link().join().crit.getText())
                        .append(inner.contains(a) ? " " : " + ")
                        .append(entityOfAlias.get(a))
                        .append(" ")
                        .append(a);
            }
            for (String x : crossed) {
                g.append(", ")
                        .append(home)
                        .append(" CROSS ")
                        .append(entityOfAlias.get(x))
                        .append(" ")
                        .append(x);
            }
            return new Domain(
                    anchor(select, g.toString()),
                    applied.isEmpty() ? "" : "\n FILTER " + String.join(" AND ", applied));
        }

        private String graph() {
            ParserRuleContext last =
                    select.link().isEmpty()
                            ? select.source()
                            : select.link(select.link().size() - 1);
            return Mapped.mark(
                    'V',
                    select.start.getStartIndex(),
                    last.stop.getStopIndex(),
                    select.start
                            .getInputStream()
                            .getText(
                                    Interval.of(
                                            select.start.getStartIndex(),
                                            last.stop.getStopIndex())));
        }

        /** The expression as written, each agg call as {table.measure}. */
        private String shownText(
                KQLParser.ExpressionContext e, List<KQLParser.FunctionContext> calls) {
            int from = e.start.getStartIndex();
            StringBuilder sb =
                    new StringBuilder(
                            e.start
                                    .getInputStream()
                                    .getText(Interval.of(from, e.stop.getStopIndex())));
            for (int i = calls.size() - 1; i >= 0; i--) {
                var c = calls.get(i);
                sb.replace(
                        c.start.getStartIndex() - from,
                        c.stop.getStopIndex() + 1 - from,
                        "{" + tableOf(c) + "." + measureOf(c).getName() + "}");
            }
            return sb.toString();
        }

        private String outerItem(
                KQLParser.FetchItemContext item, Map<KQLParser.FetchItemContext, Integer> keyOf) {
            var e = item.expression();
            StringBuilder sb = new StringBuilder();
            String header = item.h == null ? null : item.h.getText();
            if (keyOf.containsKey(item)) {
                int k = keyOf.get(item) + 1;
                sb.append(direct ? copy(e) : (rollup ? "r.k" : "t.k") + k);
                if (header == null) {
                    header =
                            e.field() != null && e.getChildCount() == 1
                                    ? e.field().name.getText()
                                    : "k" + k;
                }
            } else {
                sb.append(replaceAggs(e));
                var calls = aggCalls(e);
                if (header == null
                        && calls.size() == 1
                        && e.function() == calls.get(0)
                        && e.getChildCount() == 1) {
                    header = measureOf(calls.get(0)).getName();
                }
                if (header != null && !calls.isEmpty()) {
                    List<String> read =
                            calls.stream().flatMap(c -> readsOf(c).stream()).distinct().toList();
                    // exactly one measure, or computed from measures: round(agg(..), 2), a ratio
                    columns.put(
                            header,
                            calls.size() == 1
                                            && e.function() == calls.get(0)
                                            && e.getChildCount() == 1
                                            && read.size() == 1
                                    ? OutputColumn.measure(read.get(0))
                                    : new OutputColumn(read, shownText(e, calls)));
                }
            }
            if (header != null) {
                sb.append(' ').append(header);
            }
            if (item.label != null) {
                sb.append(' ').append(item.label.getText());
            }
            if (item.ASC() != null) {
                sb.append(" ASC");
            }
            if (item.DESC() != null) {
                sb.append(" DESC");
            }
            if (item.idx != null) {
                sb.append(' ').append(item.idx.getText());
            }
            return anchor(item, sb.toString());
        }

        /** A copy of the node's text from the input: it maps back character for character. */
        private String copy(ParserRuleContext ctx) {
            return Mapped.mark('V', ctx.start.getStartIndex(), ctx.stop.getStopIndex(), text(ctx));
        }

        /** Text from {@code offset} of the input, that has been cut up by the caller. */
        private String verbatim(int offset, String text) {
            return Mapped.mark('V', offset, offset + text.length() - 1, text);
        }

        /** Text the rewriter made: all of it maps back to the node that caused it. */
        private String anchor(ParserRuleContext ctx, String text) {
            return Mapped.mark('A', ctx.start.getStartIndex(), ctx.stop.getStopIndex(), text);
        }

        private Use useOf(KQLParser.FunctionContext call) {
            var f = call.argument(0).expression().field();
            return uses.get(f.alias.getText() + "." + f.name.getText());
        }

        private Derived derivedOf(KQLParser.FunctionContext call) {
            var f = call.argument(0).expression().field();
            return derived.get(f.alias.getText() + "." + f.name.getText());
        }

        private Measure measureOf(KQLParser.FunctionContext call) {
            Derived d = derivedOf(call);
            return d != null ? d.measure() : useOf(call).measure;
        }

        private String tableOf(KQLParser.FunctionContext call) {
            if (derivedOf(call) != null) {
                var f = call.argument(0).expression().field();
                return Tables.text(tableOfAlias(f.alias.getText()));
            }
            return useOf(call).layer.table.getName();
        }

        /** The measures a call reads: itself, or what a derived measure is made of. */
        private List<String> readsOf(KQLParser.FunctionContext call) {
            Derived d = derivedOf(call);
            if (d == null) {
                return List.of(tableOf(call) + "." + measureOf(call).getName());
            }
            return d.leaves().values().stream()
                    .map(u -> u.layer.table.getName() + "." + u.measure.getName())
                    .distinct()
                    .toList();
        }

        private String columnOf(Use u) {
            return direct ? u.direct : rollup ? "r." + u.column() : "max(t." + u.column() + ")";
        }

        /** The expression of a derived measure, the measures it reads replaced by their columns. */
        private String expandDerived(Derived d) {
            var e = d.expression();
            int base = e.start.getStartIndex();
            String src = e.start.getInputStream().getText(Interval.of(base, e.stop.getStopIndex()));
            StringBuilder sb = new StringBuilder();
            int at = 0;
            List<KQLParser.FunctionContext> calls = new ArrayList<>(d.leaves().keySet());
            calls.sort(Comparator.comparingInt(c -> c.start.getStartIndex()));
            for (var c : calls) {
                sb.append(src, at, c.start.getStartIndex() - base)
                        .append(columnOf(d.leaves().get(c)));
                at = c.stop.getStopIndex() + 1 - base;
            }
            return "(" + sb.append(src.substring(at)) + ")";
        }

        /** The text of a node with every agg(...) call replaced by the merged column. */
        private String replaceAggs(ParserRuleContext ctx) {
            List<KQLParser.FunctionContext> calls = aggCalls(ctx);
            calls.sort(Comparator.comparingInt(c -> c.start.getStartIndex()));
            String src = text(ctx);
            int base = ctx.start.getStartIndex();
            StringBuilder sb = new StringBuilder();
            int at = 0;
            for (var call : calls) {
                int from = call.start.getStartIndex() - base;
                int to = call.stop.getStopIndex() - base + 1;
                sb.append(verbatim(base + at, src.substring(at, from)))
                        .append(
                                anchor(
                                        call,
                                        derivedOf(call) != null
                                                ? expandDerived(derivedOf(call))
                                                : columnOf(useOf(call))));
                at = to;
            }
            return sb.append(verbatim(base + at, src.substring(at))).toString();
        }
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Rewrites a whole query: every select that reads a measure directly, innermost first. The
     * blocks of a select are put in front of the block (or the main query) that holds it, and the
     * select itself is replaced by the query that reads them, so a sub-query, a WITH block of the
     * user and a branch of a set operation each stay where they were and read their measures.
     */
    private final class Driver {
        private final List<Mapped> parts = new ArrayList<>(); // the WITH blocks, as text
        private Mapped main;
        private final Map<String, OutputColumn> columns = new LinkedHashMap<>();
        private final String original;

        Driver(String original) {
            this.original = original;
        }

        Rewritten run() {
            KQLParser.QueryContext q;
            try {
                q = parse(original);
            } catch (Refusal r) {
                // a syntax error of the query itself: the parser's position is the user's
                if (r.panicFrom > 0 && r.panicTo > 0 && !r.located()) {
                    int line = 1;
                    int i = 0;
                    while (line < r.panicFrom && i < original.length()) {
                        if (original.charAt(i++) == '\n') {
                            line++;
                        }
                    }
                    r.from = Math.min(i + r.panicTo - 1, original.length() - 1);
                    r.to = r.from;
                }
                throw r;
            }
            reservedNames(original);
            if (q.WITH() != null) {
                for (var block : q.block()) {
                    parts.add(Mapped.identity(text(block), block.start.getStartIndex()));
                }
            }
            main = Mapped.identity(text(q.set()), q.set().start.getStartIndex());
            int total = marked(q).size();
            int round = 0;
            while (true) {
                int[] starts = new int[parts.size() + 1];
                Mapped fullMapped = assemble(starts);
                String full = fullMapped.text;
                q = parse(full);
                List<KQLParser.SelectContext> marked = marked(q);
                if (marked.isEmpty()) {
                    return new Rewritten(
                            full,
                            columns,
                            List.of(),
                            SourceMap.of(original, fullMapped),
                            List.of());
                }
                KQLParser.SelectContext s = innermost(marked);
                Run run =
                        new Run(
                                fullMapped.slice(
                                        s.start.getStartIndex(), s.stop.getStopIndex() + 1),
                                total == 1 ? "" : "q" + (++round));
                Rewritten r = run.run();

                int at = s.start.getStartIndex();
                int part = parts.size(); // the main query, unless the select is in a block
                for (int i = 0; i < parts.size(); i++) {
                    int end = i + 1 < parts.size() ? starts[i + 1] : starts[parts.size()];
                    if (at >= starts[i] && at < end) {
                        part = i;
                        break;
                    }
                }
                int base = part < parts.size() ? starts[part] : starts[parts.size()];
                Mapped old = part < parts.size() ? parts.get(part) : main;
                Mapped replaced =
                        Mapped.concat(
                                old.slice(0, at - base),
                                run.decode(run.finalQuery),
                                old.slice(s.stop.getStopIndex() + 1 - base, old.length()));
                if (part < parts.size()) {
                    parts.set(part, replaced);
                } else {
                    main = replaced;
                    if (!hasSelectAbove(s)) {
                        r.columns().forEach(columns::putIfAbsent);
                    }
                }
                parts.addAll(part, run.blocks.stream().map(run::decode).toList());
            }
        }

        /**
         * The blocks the rewriter makes are named aggd1, aggm1, aggu, aggr (and q2aggd1 ... for
         * further selects): a query that uses such a name itself would clash with them.
         */
        private void reservedNames(String text) {
            Matcher m = GENERATED.matcher(text);
            if (m.find()) {
                Refusal r =
                        new Refusal(
                                "the name '"
                                        + m.group()
                                        + "' is reserved for the blocks that agg() generates");
                r.from = m.start();
                r.to = m.end() - 1;
                throw r;
            }
        }

        /** The text of the query, and where each part starts in it. */
        private Mapped assemble(int[] starts) {
            if (parts.isEmpty()) {
                starts[0] = 0;
                return main;
            }
            int last = Math.max(0, original.length() - 1);
            List<Mapped> out = new ArrayList<>();
            out.add(Mapped.generated("WITH\n", 0, last));
            int length = out.get(0).length();
            for (int i = 0; i < parts.size(); i++) {
                starts[i] = length;
                out.add(parts.get(i));
                Mapped sep = Mapped.generated(i + 1 < parts.size() ? ",\n" : "\n", 0, last);
                out.add(sep);
                length += parts.get(i).length() + sep.length();
            }
            starts[parts.size()] = length;
            out.add(main);
            return Mapped.concat(out);
        }

        /** The selects that read a measure directly (not through a select inside them). */
        private List<KQLParser.SelectContext> marked(KQLParser.QueryContext q) {
            List<KQLParser.FunctionContext> fns = new ArrayList<>();
            collect(q, KQLParser.FunctionContext.class, fns);
            fns.removeIf(f -> !"agg".equals(f.func.getText()));
            java.util.Set<KQLParser.SelectContext> out = new java.util.LinkedHashSet<>();
            for (var f : fns) {
                for (ParseTree t = f.getParent(); t != null; t = t.getParent()) {
                    if (t instanceof KQLParser.SelectContext sel) {
                        out.add(sel);
                        break;
                    }
                }
            }
            return new ArrayList<>(out);
        }

        private KQLParser.SelectContext innermost(List<KQLParser.SelectContext> marked) {
            for (var s : marked) {
                boolean hasInner = false;
                for (var other : marked) {
                    if (other != s
                            && other.start.getStartIndex() >= s.start.getStartIndex()
                            && other.stop.getStopIndex() <= s.stop.getStopIndex()) {
                        hasInner = true;
                    }
                }
                if (!hasInner) {
                    return s;
                }
            }
            return marked.get(0);
        }

        private boolean hasSelectAbove(KQLParser.SelectContext s) {
            for (ParseTree t = s.getParent(); t != null; t = t.getParent()) {
                if (t instanceof KQLParser.SelectContext) {
                    return true;
                }
            }
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Measures that pass through blocks. A {@code WITH} block may fetch a measure of its table as a
     * column ({@code FETCH e.deptno deptno, e.sum_sal payroll}); nothing is evaluated there, the
     * select that reads the block evaluates it ({@code agg(s.payroll)}), over the rows of the
     * block. A block like that is a view over rows, so it is expanded: the select that reads it
     * takes its source graph and its filter, and each column of the block is replaced by what the
     * block fetched. The chain of blocks one reads from another is expanded one step at a time.
     * What is left is a query without those blocks, which the rewriter handles as it always did.
     *
     * <p>Only a select with the block as its one source (no link) and an {@code agg()} over a
     * column of it is expanded; the block must not group, aggregate, be distinct or limit its rows,
     * since then its rows are not the rows of its source. Positions of a refusal in a query that
     * was expanded refer to the expanded text.
     */
    private String passThrough(String kql) {
        if (kql == null || !kql.contains("WITH")) {
            return kql;
        }
        String text = kql;
        java.util.Set<String> expanded = new java.util.LinkedHashSet<>();
        // The blocks more than one select reads, as the query was written. Decided once, so that
        // every reader of such a block gets the same form, whatever the order of the selects.
        java.util.Set<String> shared = new java.util.HashSet<>();
        {
            List<KQLParser.SelectContext> all = new ArrayList<>();
            collect(parse(text), KQLParser.SelectContext.class, all);
            java.util.Map<String, Integer> readers = new java.util.HashMap<>();
            for (var sel : all) {
                if (sel.source().name != null) {
                    readers.merge(sel.source().name.getText(), 1, Integer::sum);
                }
            }
            readers.forEach(
                    (k, v) -> {
                        if (v > 1) {
                            shared.add(k);
                        }
                    });
        }
        for (int guard = 0; guard < 200; guard++) {
            KQLParser.QueryContext q = parse(text);
            if (q.WITH() == null) {
                return text;
            }
            Map<String, KQLParser.BlockContext> blocks = new LinkedHashMap<>();
            for (var b : q.block()) {
                if (b.ID() != null && b.set() != null) {
                    blocks.put(b.ID().getText(), b);
                }
            }
            List<KQLParser.SelectContext> selects = new ArrayList<>();
            collect(q, KQLParser.SelectContext.class, selects);
            KQLParser.SelectContext target = null;
            KQLParser.BlockContext via = null;
            for (var sel : selects) {
                var b = readsBlockMeasure(sel, blocks);
                if (b != null) {
                    target = sel;
                    via = b;
                    break;
                }
            }
            if (target == null) {
                return dropExpanded(text, q, expanded);
            }
            String kept = keepBlocks ? keepBlocks(text, target, via, blocks, shared) : null;
            if (kept != null) {
                text = kept;
                continue;
            }
            expanded.add(via.ID().getText());
            text = expandBlock(text, target, via);
        }
        throw new Refusal("blocks that pass measures through are nested too deep");
    }

    /**
     * One change to the text of a query: the characters from..to (inclusive) become {@code with}.
     */
    private record Edit(int from, int to, String with) {}

    /** The label a fetch item gives its column: its header, else the name of a bare field. */
    private static String labelOf(KQLParser.FetchItemContext item) {
        if (item.h != null) {
            return item.h.getText();
        }
        var e = item.expression();
        return e.field() != null && e.getChildCount() == 1 ? e.field().name.getText() : null;
    }

    /** A block whose rows are rows of its source: no grouping, no aggregate, no limit. */
    private boolean rowBlock(KQLParser.SelectContext b) {
        var fetch = b.fetchClause();
        if (fetch == null
                || fetch.DISTINCT() != null
                || fetch.ROLLUP() != null
                || b.limitClause() != null) {
            return false;
        }
        List<KQLParser.FunctionContext> fns = new ArrayList<>();
        collect(b, KQLParser.FunctionContext.class, fns);
        return fns.stream()
                .noneMatch(
                        f ->
                                "agg".equals(f.func.getText())
                                        || isAggregate(f.func.getText())
                                        || f.window() != null);
    }

    /**
     * Lets the blocks stay where they are: a block that fetches a measure ({@code e.sum_sal
     * payroll}) fetches the rows' value instead ({@code e.sal payroll}), and the select that
     * evaluates it with {@code agg(u.payroll)} writes the aggregate of the measure over that column
     * ({@code sum(u.payroll)}). Blocks in between only pass the column on. This is what the query
     * means, and it keeps the user's blocks in the SQL. Only for a measure that is one aggregate
     * over one expression of the columns of its table (no joins), read by this one select through
     * blocks that nothing else reads; {@code null} when that does not hold, and the blocks are
     * expanded instead.
     */
    private String keepBlocks(
            String text,
            KQLParser.SelectContext target,
            KQLParser.BlockContext via,
            Map<String, KQLParser.BlockContext> blocks,
            java.util.Set<String> shared) {
        String alias = target.source().alias.getText();
        List<Edit> edits = new ArrayList<>();
        java.util.Set<String> lowered = new java.util.HashSet<>();
        List<KQLParser.FunctionContext> fns = new ArrayList<>();
        collect(target, KQLParser.FunctionContext.class, fns);
        List<KQLParser.FunctionContext> aggs = new ArrayList<>();
        for (var f : fns) {
            if (!"agg".equals(f.func.getText())) {
                continue;
            }
            // only the calls that read the block; an agg of another source is not ours
            if (f.argument().size() != 1
                    || f.argument(0).expression() == null
                    || f.argument(0).expression().field() == null
                    || f.argument(0).expression().getChildCount() != 1
                    || !alias.equals(f.argument(0).expression().field().alias.getText())) {
                return null;
            }
            aggs.add(f);
        }
        if (aggs.isEmpty()) {
            return null;
        }
        for (var f : aggs) {
            String column = f.argument(0).expression().field().name.getText();
            String fn = traceMeasure(column, via, blocks, shared, edits, lowered);
            if (fn == null) {
                return null;
            }
            edits.add(
                    new Edit(
                            f.start.getStartIndex(),
                            f.stop.getStopIndex(),
                            fn + "(" + alias + "." + column + ")"));
        }
        // the column of a measure is read nowhere but by those calls
        List<KQLParser.FieldContext> fields = new ArrayList<>();
        collect(target, KQLParser.FieldContext.class, fields);
        for (var f : fields) {
            if (alias.equals(f.alias.getText()) && lowered.contains(f.name.getText())) {
                boolean inAgg = false;
                for (var a : aggs) {
                    inAgg |=
                            a.start.getStartIndex() <= f.start.getStartIndex()
                                    && f.stop.getStopIndex() <= a.stop.getStopIndex();
                }
                if (!inAgg) {
                    return null;
                }
            }
        }
        // A column read through a block keeps its name as the header, as in the flat form (core
        // would call an unlabeled column of a block 'Col: n').
        if (target.fetchClause() != null) {
            for (var item : target.fetchClause().fetchItem()) {
                var e = item.expression();
                if (item.h == null
                        && e.field() != null
                        && e.getChildCount() == 1
                        && alias.equals(e.field().alias.getText())) {
                    edits.add(
                            new Edit(
                                    e.start.getStartIndex(),
                                    e.stop.getStopIndex(),
                                    text(e) + " " + e.field().name.getText()));
                }
            }
        }
        edits.sort((x, y) -> y.from() - x.from());
        StringBuilder out = new StringBuilder(text);
        int last = Integer.MAX_VALUE;
        for (var e : edits) {
            if (e.to() >= last) {
                continue; // the same measure traced twice: one edit is enough
            }
            out.replace(e.from(), e.to() + 1, e.with());
            last = e.from();
        }
        return out.toString();
    }

    /**
     * Follows a column from the select down the chain of blocks to the block over an entity. Adds
     * the edit that makes that block fetch the value, and returns the name of the aggregate
     * function the select applies; {@code null} if the column is not a measure that way.
     */
    private String traceMeasure(
            String column,
            KQLParser.BlockContext via,
            Map<String, KQLParser.BlockContext> blocks,
            java.util.Set<String> shared,
            List<Edit> edits,
            java.util.Set<String> lowered) {
        KQLParser.BlockContext cur = via;
        String name = column;
        for (int depth = 0; depth < 50; depth++) {
            if (cur.set() == null || cur.set().select() == null) {
                return null;
            }
            KQLParser.SelectContext b = cur.set().select();
            if (!rowBlock(b) || !b.link().isEmpty() || b.source().name == null) {
                return null;
            }
            // read by one select only: no other reader may see the value instead of the measure
            String block = cur.ID().getText();
            if (shared.contains(block)) {
                return null;
            }
            KQLParser.FetchItemContext item = null;
            for (var i : b.fetchClause().fetchItem()) {
                if (name.equals(labelOf(i))) {
                    item = i;
                }
            }
            if (item == null
                    || item.expression().field() == null
                    || item.expression().getChildCount() != 1
                    || !b.source()
                            .alias
                            .getText()
                            .equals(item.expression().field().alias.getText())) {
                return null;
            }
            // the measure column is not used to filter either
            if (b.filterClause() != null) {
                List<KQLParser.FieldContext> used = new ArrayList<>();
                collect(b.filterClause(), KQLParser.FieldContext.class, used);
                String src = b.source().alias.getText();
                String col = item.expression().field().name.getText();
                if (used.stream()
                        .anyMatch(
                                f ->
                                        src.equals(f.alias.getText())
                                                && col.equals(f.name.getText()))) {
                    return null;
                }
            }
            String next = item.expression().field().name.getText();
            var below = blocks.get(b.source().name.getText());
            if (below != null) {
                cur = below;
                name = next;
                continue;
            }
            // the block over an entity: the column is a measure of it
            var entity = model.getEntity(b.source().name.getText()).orElse(null);
            if (entity == null) {
                return null;
            }
            TableIdentifier tableName = Tables.identifier(entity);
            var m = Measures.find(measures, tableName, next).orElse(null);
            if (m == null || (m.getJoins() != null && !m.getJoins().isEmpty())) {
                return null;
            }
            KQLParser.QueryContext mq;
            try {
                mq = parse("FIND t x FETCH " + m.getExpression());
            } catch (Refusal r) {
                return null;
            }
            var ms = mq.set() == null ? null : mq.set().select();
            if (ms == null
                    || ms.fetchClause() == null
                    || ms.fetchClause().fetchItem().size() != 1
                    || ms.filterClause() != null
                    || !ms.link().isEmpty()) {
                return null;
            }
            var me = ms.fetchClause().fetchItem(0).expression();
            var call = me.function();
            if (call == null
                    || me.getChildCount() != 1
                    || call.window() != null
                    || !isAggregate(call.func.getText())
                    || call.argument().size() > 1) {
                return null;
            }
            String value;
            if (call.argument().isEmpty()) {
                if (!"count".equals(call.func.getText())) {
                    return null;
                }
                value = "1"; // count() counts rows: count the 1 of each
            } else {
                var arg = call.argument(0).expression();
                if (arg == null) {
                    return null;
                }
                List<KQLParser.FieldContext> fs = new ArrayList<>();
                collect(arg, KQLParser.FieldContext.class, fs);
                List<KQLParser.FunctionContext> inner = new ArrayList<>();
                collect(arg, KQLParser.FunctionContext.class, inner);
                List<KQLParser.LambdaContext> lambdas = new ArrayList<>();
                collect(arg, KQLParser.LambdaContext.class, lambdas);
                if (!fs.isEmpty()
                        || !lambdas.isEmpty()
                        || inner.stream().anyMatch(f -> isAggregate(f.func.getText()))) {
                    return null;
                }
                List<KQLParser.ParamContext> params = new ArrayList<>();
                collect(arg, KQLParser.ParamContext.class, params);
                params.sort((x, y) -> y.start.getStartIndex() - x.start.getStartIndex());
                String src = text(arg);
                int base = arg.start.getStartIndex();
                for (var pr : params) {
                    src =
                            src.substring(0, pr.start.getStartIndex() - base)
                                    + b.source().alias.getText()
                                    + "."
                                    + pr.getText()
                                    + src.substring(pr.stop.getStopIndex() + 1 - base);
                }
                value = src;
            }
            var fe = item.expression();
            edits.add(
                    new Edit(
                            fe.start.getStartIndex(),
                            fe.stop.getStopIndex(),
                            value + (item.h == null ? " " + next : "")));
            lowered.add(column);
            return call.func.getText();
        }
        return null;
    }

    /** The block a select reads measures of: its one source, with an agg() over its columns. */
    private KQLParser.BlockContext readsBlockMeasure(
            KQLParser.SelectContext sel, Map<String, KQLParser.BlockContext> blocks) {
        if (sel.source().name == null) {
            return null;
        }
        var block = blocks.get(sel.source().name.getText());
        if (block == null) {
            return null;
        }
        boolean linked = !sel.link().isEmpty();
        String alias = sel.source().alias.getText();
        List<KQLParser.FunctionContext> fns = new ArrayList<>();
        collect(sel, KQLParser.FunctionContext.class, fns);
        for (var f : fns) {
            if (!"agg".equals(f.func.getText())) {
                continue;
            }
            List<KQLParser.FieldContext> fields = new ArrayList<>();
            collect(f, KQLParser.FieldContext.class, fields);
            if (fields.stream().anyMatch(x -> alias.equals(x.alias.getText()))) {
                if (linked) {
                    throw new Refusal(
                            "agg() over a column of block '"
                                    + sel.source().name.getText()
                                    + "' needs the block as the only source of the select; it is"
                                    + " linked to other sources");
                }
                return block;
            }
        }
        return null;
    }

    /** Whether the field is inside an agg() call below {@code root}. */
    private static boolean insideAgg(ParseTree field, ParseTree root) {
        for (ParseTree t = field.getParent(); t != null && t != root; t = t.getParent()) {
            if (t instanceof KQLParser.FunctionContext f && "agg".equals(f.func.getText())) {
                return true;
            }
        }
        return false;
    }

    /** Whether the expression is a bare measure of the entity the block reads. */
    private boolean holdsMeasure(KQLParser.SelectContext block, KQLParser.ExpressionContext e) {
        if (e.field() == null
                || e.getChildCount() != 1
                || block.source().name == null
                || !block.source().alias.getText().equals(e.field().alias.getText())) {
            return false;
        }
        var entity = model.getEntity(block.source().name.getText()).orElse(null);
        if (entity == null) {
            return false;
        }
        TableIdentifier table = Tables.identifier(entity);
        return Measures.find(measures, table, e.field().name.getText()).isPresent();
    }

    /** The select with the source and the columns of the block it reads put in. */
    private String expandBlock(
            String text, KQLParser.SelectContext s, KQLParser.BlockContext block) {
        String name = block.ID().getText();
        var bset = block.set();
        if (bset.select() == null) {
            throw new Refusal(
                    "block '" + name + "' is a set operation: a measure cannot pass through it");
        }
        KQLParser.SelectContext b = bset.select();
        var fetch = b.fetchClause();
        if (fetch == null
                || fetch.DISTINCT() != null
                || fetch.ROLLUP() != null
                || b.limitClause() != null) {
            throw new Refusal(
                    "block '"
                            + name
                            + "' groups, is distinct or limits its rows: a measure cannot pass"
                            + " through it");
        }
        List<KQLParser.FunctionContext> fns = new ArrayList<>();
        collect(b, KQLParser.FunctionContext.class, fns);
        for (var f : fns) {
            String fn = f.func.getText();
            if ("agg".equals(fn) || isAggregate(fn) || f.window() != null) {
                throw new Refusal(
                        "block '" + name + "' aggregates: a measure cannot pass through it");
            }
        }
        // what each column of the block is
        Map<String, KQLParser.ExpressionContext> columns = new LinkedHashMap<>();
        for (var item : fetch.fetchItem()) {
            String label = null;
            if (item.h != null) {
                label = item.h.getText();
            } else if (item.expression().field() != null
                    && item.expression().getChildCount() == 1) {
                label = item.expression().field().name.getText();
            }
            if (label != null) {
                columns.put(label, item.expression());
            }
        }
        String alias = s.source().alias.getText();
        java.util.function.Function<ParserRuleContext, String> over =
                ctx -> {
                    List<KQLParser.FieldContext> fields = new ArrayList<>();
                    collect(ctx, KQLParser.FieldContext.class, fields);
                    fields.removeIf(f -> !alias.equals(f.alias.getText()));
                    fields.sort((x, y) -> y.start.getStartIndex() - x.start.getStartIndex());
                    String out = text(ctx);
                    int base = ctx.start.getStartIndex();
                    for (var f : fields) {
                        var expr = columns.get(f.name.getText());
                        if (expr == null) {
                            throw new Refusal(
                                    "block '"
                                            + name
                                            + "' has no column '"
                                            + f.name.getText()
                                            + "'");
                        }
                        if (!insideAgg(f, ctx) && holdsMeasure(b, expr)) {
                            throw new Refusal(
                                    "column '"
                                            + f.name.getText()
                                            + "' of block '"
                                            + name
                                            + "' is a measure: evaluate it with agg(), it cannot be"
                                            + " used as a value");
                        }
                        boolean simple = expr.field() != null && expr.getChildCount() == 1;
                        String repl = simple ? text(expr) : "(" + text(expr) + ")";
                        out =
                                out.substring(0, f.start.getStartIndex() - base)
                                        + repl
                                        + out.substring(f.stop.getStopIndex() + 1 - base);
                    }
                    return out;
                };
        ParserRuleContext last = b.link().isEmpty() ? b.source() : b.link(b.link().size() - 1);
        StringBuilder sb = new StringBuilder("FIND ");
        sb.append(
                b.start
                        .getInputStream()
                        .getText(
                                Interval.of(
                                        b.start.getStartIndex() + 5, last.stop.getStopIndex())));
        String bFilter =
                b.filterClause() == null ? null : text(b.filterClause().logical_expression());
        String sFilter =
                s.filterClause() == null ? null : over.apply(s.filterClause().logical_expression());
        if (bFilter != null && sFilter != null) {
            sb.append("\nFILTER (").append(bFilter).append(") AND (").append(sFilter).append(")");
        } else if (bFilter != null || sFilter != null) {
            sb.append("\nFILTER ").append(bFilter != null ? bFilter : sFilter);
        }
        // The columns the select shows keep the names they had: a column of the block named
        // without a header of its own gets the name of the column as its header.
        var sf = s.fetchClause();
        List<String> shown = new ArrayList<>();
        for (var item : sf.fetchItem()) {
            var e = item.expression();
            String expression = over.apply(e);
            String rest = text.substring(e.stop.getStopIndex() + 1, item.stop.getStopIndex() + 1);
            boolean bare =
                    item.h == null
                            && e.field() != null
                            && e.getChildCount() == 1
                            && alias.equals(e.field().alias.getText());
            shown.add(expression + (bare ? " " + e.field().name.getText() : "") + rest);
        }
        sb.append("\nFETCH ")
                .append(sf.DISTINCT() != null ? "DISTINCT " : "")
                .append(String.join(", ", shown))
                .append(sf.ROLLUP() != null ? " ROLLUP" : "");
        if (s.limitClause() != null) {
            sb.append("\n").append(text(s.limitClause()));
        }
        return text.substring(0, s.start.getStartIndex())
                + sb
                + text.substring(s.stop.getStopIndex() + 1);
    }

    /**
     * The blocks that were expanded and that no select reads any more are taken out; a block that
     * only the blocks taken out read goes with them.
     */
    private String dropExpanded(String text, KQLParser.QueryContext q, java.util.Set<String> gone) {
        while (!gone.isEmpty()) {
            List<KQLParser.SelectContext> selects = new ArrayList<>();
            collect(q, KQLParser.SelectContext.class, selects);
            java.util.Set<String> read = new java.util.HashSet<>();
            for (var sel : selects) {
                if (sel.source().name != null) {
                    read.add(sel.source().name.getText());
                }
                for (var l : sel.link()) {
                    if (l.source().name != null) {
                        read.add(l.source().name.getText());
                    }
                }
            }
            List<String> kept = new ArrayList<>();
            boolean dropped = false;
            for (var b : q.block()) {
                String n = b.ID() == null ? "" : b.ID().getText();
                if (gone.contains(n) && !read.contains(n)) {
                    dropped = true;
                } else {
                    kept.add(text(b));
                }
            }
            if (!dropped) {
                return text;
            }
            String set = text(q.set());
            text = kept.isEmpty() ? set : "WITH\n" + String.join(",\n", kept) + "\n" + set;
            if (kept.isEmpty()) {
                return text;
            }
            q = parse(text);
        }
        return text;
    }

    // ---------------------------------------------------------------------------------------

    private static void conjuncts(
            KQLParser.Logical_expressionContext c, List<KQLParser.Logical_expressionContext> out) {
        if (c.AND() != null && c.left != null && c.right != null) {
            conjuncts(c.left, out);
            conjuncts(c.right, out);
        } else {
            out.add(c);
        }
    }

    private static <T extends ParseTree> void collect(ParseTree t, Class<T> type, List<T> out) {
        if (type.isInstance(t)) {
            out.add(type.cast(t));
        }
        for (int i = 0; i < t.getChildCount(); i++) {
            collect(t.getChild(i), type, out);
        }
    }

    private static String text(ParserRuleContext ctx) {
        return ctx.start
                .getInputStream()
                .getText(Interval.of(ctx.start.getStartIndex(), ctx.stop.getStopIndex()));
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
