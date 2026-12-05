# Verification: what a release was tested on, and how that is recorded

```
./gradlew verify
```

runs the three suites anew (`test` on the northwind corpus, `tpcdsTest`, `scottTest`), goes on past a
failing suite, and writes `docs/verification/<version>.md` from the results, also when something failed.
The record names the version, date, commit, the pinned versions of core and the three catalogs, and for
every suite the commit of the corpus checkout it read, tests, skipped and failed.

A suite is **verified** only when tests ran, none was skipped and none failed. The scott suite skips the
cases that compare against `expected.sql` of Apache Ossie unless a checkout is given
(`-Possie.root=...`), and the record then says "not verified".

The task refuses to write from a tree with changes in tracked files (`-PallowDirty=true` for a trial
run; `docs/verification` itself is exempt). The measures run on DuckDB inside the test process; the other
dialects are run by the measures corpus tests of koryki-java/core, whose record is its own.

Before a release: check out the corpus repositories at their released commits, run `verify` on the commit
to be tagged, read the last line of the record, and commit it.
