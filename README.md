![](https://dev.lutece.paris.fr/jenkins/buildStatus/icon?job=tech-plugin-liquibase-deploy)
[![Alerte](https://dev.lutece.paris.fr/sonar/api/project_badges/measure?project=fr.paris.lutece.plugins%3Aplugin-liquibase&metric=alert_status)](https://dev.lutece.paris.fr/sonar/dashboard?id=fr.paris.lutece.plugins%3Aplugin-liquibase)
[![Line of code](https://dev.lutece.paris.fr/sonar/api/project_badges/measure?project=fr.paris.lutece.plugins%3Aplugin-liquibase&metric=ncloc)](https://dev.lutece.paris.fr/sonar/dashboard?id=fr.paris.lutece.plugins%3Aplugin-liquibase)
[![Coverage](https://dev.lutece.paris.fr/sonar/api/project_badges/measure?project=fr.paris.lutece.plugins%3Aplugin-liquibase&metric=coverage)](https://dev.lutece.paris.fr/sonar/dashboard?id=fr.paris.lutece.plugins%3Aplugin-liquibase)

# Introduction

This plugin allows for automatic execution of SQL scripts at application startup. Several modes are supported :
 
* Creation : if the database is empty, all create and init scripts will be run.
* Migration : if this plugin was not in use in the previous version, the (previously non empty) database will be configured to use the plugin.
* Update : newly detected scripts will be run.


# Configuration

By default the plugin does nothing. All configurations are defined in the `liquibase-plugin.properties` file.

## General Properties

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `liquibase.enabled.at.startup` | Enable the plugin execution at application startup| false|
|  `liquibase.safeRun` | Force liquibase to run without checking if existing files are managed by liquibase (false to bypass safety check)| true|
|  `liquibase.first.run.request` | Optional SQL query to check if this is the first run, instead of looking up the DATABASECHANGELOG table in the schema of the connection| |
|  `liquibase.empty.db.request` | Optional SQL query to check if the database is empty, instead of looking up any table in the schema of the connection| |

## Version Control

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `liquibase.accept.unstable.versions` | Include the update scripts whose target version equals the installed unstable version (alpha, beta, rc) : liquibase then runs only the changesets missing from DATABASECHANGELOG. See *Upgrade scripts of a snapshot or unstable version*| false|
|  `liquibase.accept.snapshot.versions` | Include the update scripts whose target version equals the installed snapshot version : liquibase then runs only the changesets missing from DATABASECHANGELOG. See *Upgrade scripts of a snapshot or unstable version*| false|

## Dry Run Mode

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `liquibase.dryrun` | Enable dry run mode to output SQL script instead of applying changes to the database| false|
|  `liquibase.dryrun.output.file` | Path to the output file for dry run SQL script| WEB-INF/plugins/liquibase/liquibase-dryrun.sql|

## Analytics and Logging

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `liquibase.analytics.enabled` | Enable sending analytics to Liquibase| false|
|  `liquibase.sql.logLevel` | Set log level for SQL output (OFF, SEVERE, WARNING, INFO, CONFIG, FINE, FINER, FINEST, ALL, DEBUG)| DEBUG|

The runner writes its milestones at the INFO level on the `lutece.init` logger: the database at the start, then one line at the end with the duration, the number of changesets executed or recorded without being executed, and the number of files included. The decision taken on each SQL file is at the DEBUG level on the `lutece.init.liquibase` logger: on Open Liberty, `lutece.init.liquibase=fine` in the trace specification gives it back. The URL of the database is not written. The other messages of the plugin, mostly errors, are on the logger of each class, below `fr.paris.lutece.plugins.liquibase` (they were on `lutece.application`): this is why the plugin needs lutece-core 8.1.0, whose `log4j2.xml` declares `fr.paris.lutece`.

## Migration Mode

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `liquibase.migration.mode` | Enable migration mode to update plugin and theme versions in datastore without applying liquibase changesets| false|
|  `liquibase.accept.myisam.tables` | MySQL / MariaDB : let a takeover start (first liquibase run, migration mode) go on with a WARN, instead of stopping, when the schema holds MyISAM tables. It does not make the takeover possible, it only moves the failure (see the MyISAM caution of the takeover)| false|

## Error Handling

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `liquibase.failOnError` | Stop on SQL error in a changeset (true) or continue with the next changesets (false)| true|

With `liquibase.failOnError=false`, `failOnError:false` is added to the declaration line of each changeset (`-- changeset …`) of the files given to liquibase, never to another line : liquibase leaves the changeset attributes out of the checksum, so a start with the option and a normal start afterwards validate the same checksums.

A changeset without any statement (only comments or liquibase directives) is left out of its file with a WARN : liquibase refuses it ("'sql' is required") and would stop the startup, even when the changeset is only marked as executed. It is never recorded in `DATABASECHANGELOG` ; a statement added to it later runs once.

A database holding only the liquibase tables (`DATABASECHANGELOG`, `DATABASECHANGELOGLOCK`, or the names set by `liquibase.databaseChangeLogTableName` / `liquibase.databaseChangeLogLockTableName`) is empty : the run creates the lock table to take its lock, and a first startup stopped before its first changeset (a kill, a timeout) is started over by the next one.

## Changelog lock

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `liquibase.changelogLockWaitTimeInMinutes` | Minutes a start waits for the liquibase changelog lock before it fails, when nothing says that its holder is alive (liquibase setting `changelogLockWaitTimeInMinutes`).| 5 (liquibase default)|
|  `liquibase.changelogLock.sessionLock.enabled` | `true`: a start takes over the lock of a run whose database session has ended (MySQL, MariaDB, PostgreSQL). `false`: only the row of the lock table is used.| true|

A run takes the lock row of `DATABASECHANGELOGLOCK` (or of the table named by `liquibase.databaseChangeLogLockTableName`) once, before it reads anything of the database, and keeps it for the whole sequence: the state of the database (empty database, first liquibase run, MyISAM check), the pre-execution scripts, the main update, the changelog sync of the upgrade scripts, the datastore update (component versions) and, on PostgreSQL, the reset of the sequences; it releases it at the end of the run, whether the run succeeded or failed (LUT-36317). Instances started together on the same database (several replicas, a rolling update) thus run one after the other: the first one migrates, the next ones wait for the lock, then find the database up to date and replay nothing. Before LUT-36317, the lock was taken by each liquibase update, after liquibase had parsed the changelog, and the parsing creates `DATABASECHANGELOG` when it is missing: on an empty database, the second replica started in the same second failed on `Table 'DATABASECHANGELOG' already exists` (MariaDB, `relation "databasechangelog" already exists` on PostgreSQL) and stayed in 503. The lock table itself may be created by two instances at once: the run retries, and inserts the lock row without deleting the row another instance may have just locked. The dry run (`liquibase.dryrun=true`) takes no lock, it writes nothing to the database; the lock statements of liquibase go to its output as before. A takeover start stopped on MyISAM tables stops before it takes the lock, the lock table is not created.

The lock is held longer than before, for the whole run. A run killed in the middle (SIGKILL of a pod, a startup probe that gives up, a server stopped hard) leaves the row locked, with `lockedby` naming the host and address of the killed instance. Unless the next start can take it over (below), every later start then waits for the lock, fails with `Could not acquire change log lock` (critical startup service failed, HTTP 503), and does so at every start until the lock is released by hand.

Stop of the server (SIGTERM of a pod): the run ends after the changeset in progress, gives the lock back, and the next start goes on with the remaining changesets, those of an interrupted first installation included. Open Liberty closes the connections about 30 seconds after the signal: a changeset that lasts longer is cut in the middle, and the next case applies. On Kubernetes, `terminationGracePeriodSeconds`, less the `preStop` delay, must leave these 30 seconds.

Killed run (SIGKILL, out of memory, server stopped during a long changeset): the lock row stays locked, but the run also held a lock of its database session (`GET_LOCK` on MySQL / MariaDB, an advisory lock on PostgreSQL), on the connection that executes the changesets, and the database gives it back when that connection dies. The next start gets this session lock, takes the row over and says so in a WARN. An instance that is still migrating keeps its lock, however slow. MySQL and MariaDB number their sessions from the start again after a restart: a row naming the number of the session of the start itself is taken over as well, unless this session really holds the lock. `lockedby` holds, after the host, what this needs: `[db=<database server>;session=<session>;changeset=<digest of the changeset in progress>]`.

The lock is not taken over, and has to be released by hand, when the row was left by a former version of the plugin or by another tool, when the database server is no longer the same (another node of a Galera cluster, a failover, a database pod with a new name or address), behind a connection pooler in transaction mode (pgbouncer), on HSQLDB, or when `liquibase.changelogLock.sessionLock.enabled` is `false`. When the whole node of the instance is lost, the database may keep its session for a long time: the WARN gives the statement that ends it (`KILL`, `pg_terminate_backend`). After a change of database server, the WARN and the ERROR name both servers. The start does not take the lock over by itself: that its server accepts writes does not prove that the former run is dead, several nodes of a Galera cluster accept them at once.

When the run taken over was in the middle of a changeset, a WARN names it as it runs again. If it fails (MySQL / MariaDB, whose DDL is not transactional), an ERROR says so: on a first installation, empty the schema and start again; otherwise complete or undo the changeset by hand. When that changeset had been committed but not yet recorded in `DATABASECHANGELOG` (liquibase does it in a second transaction), the row says so: it is not run again, a WARN names it and it is recorded as `MARK_RAN`.

When a start has to wait for the lock, a WARN on the `lutece.init` logger names the holder, since when and for how long (`LiquibaseRunner : waiting for the changelog lock held by <lockedby> since <lockgranted> (<age>)`), at the start of the wait, with the statement that releases the lock, and then every minute. When the database session of the holder is alive, the WARN says that the migration is in progress and gives no release statement; it gives the statement that ends the session only when the row names the session that really holds the lock. While another instance is taking the lock over, the row still names the dead session, whose number may now be the one of another connection: the WARN then says that a takeover is in progress and gives no statement. When the wait gives up, an ERROR on the same logger repeats the holder and gives the statement that releases the lock for the database of the connection, with the configured table name; the start then fails as before. While the session of the holder is alive, the start does not give up: it waits for the end of the migration, however long, and the ERROR never appears.

Manual release. Check first that no other instance is migrating this database (another replica, a rolling update, a job using the same database): a lock taken a few minutes ago by an instance that is still running is a migration in progress, not a leftover, and must not be released. A pod that Kubernetes no longer lists (forced deletion) may still run and migrate for a while: check in the database that the instance has no session left (`SHOW PROCESSLIST` on MySQL / MariaDB, `pg_stat_activity` on PostgreSQL). Then release it with the statement the ERROR prints alone on its last line, ended by a semicolon, with the table name and schema of the site, to be copied as it is (psql -c, the mariadb client). Without the ERROR, PostgreSQL and HSQLDB:

```sql
UPDATE databasechangeloglock SET locked = false, lockgranted = NULL, lockedby = NULL WHERE id = 1;
```

MySQL / MariaDB:

```sql
UPDATE DATABASECHANGELOGLOCK SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1;
```

Check that the lock is free, then start again:

```sql
SELECT locked, lockgranted, lockedby FROM databasechangeloglock; -- DATABASECHANGELOGLOCK on MySQL / MariaDB
```

What becomes of the changeset the killed run had not finished is described below, case by case.

Timings: this wait only limits a start that cannot tell whether the holder is alive (row without session mark, session lock disabled, other database). It must stay below the allowance of the startup probe (for Kubernetes `failureThreshold` x `periodSeconds`), so that the ERROR is written before the probe kills the pod, and the allowance of the probe must stay above the longest migration expected (a first install, a large upgrade), so that a second replica started during a migration waits for it instead of failing, and the probe does not kill the instance that migrates. The default wait is the liquibase one, 5 minutes: raise it with `liquibase.changelogLockWaitTimeInMinutes` when a migration may last longer, never lower it below the longest migration.

Never abort a run in the middle: it is what leaves the lock held and a changeset applied in part. The core does not interrupt the LiquibaseRunner either on a slow start (LUT-36272).

Deployment: install a new database (first start on an empty database) with a single replica, or with a job that runs the migration before the replicas start; scale out once it has started. Several replicas started together on an empty database are safe (they wait for the lock), but each one waits for the whole installation, which must then fit in the startup probe of every replica.


## Interrupted migration: every case and what the plugin does

Liquibase executes a changeset, commits it, then records it in `DATABASECHANGELOG` in a second transaction. PostgreSQL undoes the whole changeset when it is cut before the commit. MySQL and MariaDB undo the data (`INSERT`, `UPDATE`, `DELETE` on InnoDB tables) but commit each `CREATE`, `ALTER`, `DROP`, `RENAME` and `TRUNCATE` at once, with what precedes it in the changeset: what is done stays. The tables below give, for each case, what the next start does and what is left to do by hand.

### Who has the lock

| Case | What the plugin does | By hand |
|---|---|---|
| Several instances start together | The first one migrates, the others wait, then find the database up to date. | Nothing |
| The migration lasts longer than `liquibase.changelogLockWaitTimeInMinutes` | The others go on waiting as long as the database session of the holder is alive. | Nothing; the startup probe must allow this time |
| Server stopped normally (SIGTERM, pod deleted) | The run ends after the changeset in progress and gives the lock back. | Nothing |
| Pod deleted by force, but its server still runs | Its database session is alive: the others wait. | Do not release the lock: check the sessions of the database first |
| Server killed (SIGKILL, out of memory), connection cut | The database ends the session; the next start takes the lock over (WARN) and goes on, see the next table. | Nothing for the lock |
| Network silent, or node lost | The database keeps the session until its own timeout: the others wait. The WARN gives the statement that ends the session. | End the session if the instance is known to be dead |
| Lock left by a former version of the plugin or by another tool, database server changed, pooler in transaction mode, HSQLDB, session lock disabled | Nothing says whether the holder is alive: the start waits, then fails, with the release statement in the ERROR. | Check that no instance migrates, then release the lock |

### Database failover during the installation

The primary server of the database is lost while the core tables are being created, and another server takes over. What is seen:

1. The changeset in progress fails (`Socket error`, `MigrationFailedException`), the site answers 503 and the lock row stays locked, `lockedby` naming the former server.
2. A WARN may say `the changelog lock could not be given back at the end of the run, its database session has ended : the next run takes it over`. This holds when the next start uses the same database server; after a failover it does not, the lock has to be released by hand.

What to do:

1. Check that the new primary accepts writes, and that no instance is still migrating.
2. Release the lock with the statement of "Manual release" above, on the new primary.
3. Start the site again (on Kubernetes, delete the pod). Do not empty the schema: when no table holds any row, the installation starts again from the beginning; otherwise see the next table.
4. Check that the lock is free and that the site answers.

Tested on Kubernetes with a replicated MariaDB, primary cut when 3 tables existed: after the release, the installation completed (352 tables, 894 changesets) without emptying the schema. It took 771 seconds on a test machine, and the startup probe, set to 600 seconds, restarted the container once: the probe must allow more than the longest installation.

### What becomes of the changeset in progress

| Where the run ended | PostgreSQL | MySQL / MariaDB | By hand |
|---|---|---|---|
| Between two changesets | The next start goes on. | The next start goes on. | Nothing |
| Inside a changeset that only changes data | Undone, runs again. | Undone (InnoDB), runs again. With a precondition and several statements, the start stops all the same (last case): the plugin does not analyse the SQL. | Nothing, or see the last case |
| After the commit of the changes, before the record in `DATABASECHANGELOG` | The lock row says that it is done: recorded as `MARK_RAN`, not run again (WARN). | The same. | Nothing |
| Same, but the content of the changeset has changed since (another image) | It is not taken for the one applied: it runs again. | The same. | If it fails, complete or undo it |
| Inside a changeset without precondition that creates or alters tables | Undone, runs again. | Runs again from its first statement (WARN). `DROP TABLE IF EXISTS` followed by `CREATE TABLE` repairs itself; an `ALTER` already applied fails (ERROR). The create script of the core is the same, but it is not recorded: the next start would take the database for a v7 one and never create the missing tables. When no table holds any row, it starts the installation again from the beginning (WARN). A single row is enough to keep the tables, as the script drops them first. | Only if it fails: complete or undo it |
| Inside a changeset of a single statement | Undone, runs again. | The statement is applied or not: the precondition, if any, decides rightly. | Nothing, unless a statement without precondition was already applied and fails |
| Inside a changeset of several statements **with a precondition**, killed or stopped by an SQL error | Undone, runs again. | **The start stops, at every start, until someone acts.** Without this, the precondition ("the table must not exist") would fail because of what is already there, and the changeset would be recorded without its end: tables missing, no error. | See below |

A changeset declared `runInTransaction:false` is treated on PostgreSQL as on MySQL / MariaDB. With `failOnError:false` (or `liquibase.failOnError=false`), a changeset that fails is accepted by its author: the run goes on and nothing stops the next start.

### A changeset with a precondition stopped in the middle

On MySQL and MariaDB, before the first statement of a changeset of several statements whose preconditions have passed, the run writes a row in the table `liquibase_started_changeset`, and deletes it in the transaction that commits the changes. The table is created the first time it is needed. A start that finds a row left stops, HTTP 503, with an ERROR on the `lutece.init` logger that names the changeset and its file. Releasing the changelog lock does not clear it, neither does another image.

First installation: empty the schema and start again. Otherwise:

1. Read the name of the changeset in the ERROR, or in the table:

   ```sql
   SELECT changeset, started_at FROM liquibase_started_changeset WHERE resolved = 0;
   ```

2. Open its SQL file and compare it with the database: tables, columns, indexes, constraints, data.
3. Either complete what is missing, or undo what was done (the changeset then runs again from its first statement). When the database holds none of its changes, there is nothing to undo.
4. Declare it resolved, with the statement of the ERROR:

   ```sql
   UPDATE liquibase_started_changeset SET resolved = 1 WHERE digest = '<digest>';
   ```

5. Start again. The precondition is evaluated again: if the changeset was completed, it is recorded as `MARK_RAN`; if it was undone, it is executed. A WARN says which of the two happened: check that it is the one expected. The row is deleted at the end of the run.

Never declare a changeset resolved without having completed or undone it: it would be recorded without its end, and only the WARN would keep a trace of it.

### Writing SQL files that do not stop in the middle

One `CREATE`, `ALTER` or `DROP` per changeset, each with its own precondition: such a changeset cannot be half applied. Put the data in a separate changeset. Do not split a changeset of a released version: its checksum and its identifier are already recorded in the databases.

# SQL dialects: the rewriting rules of build-config

The SQL files are written for MySQL / MariaDB. When the war holds `WEB-INF/classes/sql/build.properties` (the rules of `build-config`, pulled by `lutece-global-pom`), every file given to liquibase is rewritten for the database of the connection with these rules (`regexp.postgresql.*`, `regexp.hsqldb.*`, applied by `SqlRegexpHelper` of `library-sql-utils`), the same rules as the Ant initialization of `build-config`. Liquibase computes the checksums on the rewritten text : the checksums stored on PostgreSQL or HSQLDB are those of the rewritten files, and a rule is not changed for a text that databases have already run (the witness test `RewriteRulesWitnessTest` freezes the output of the rules on the statements they already rewrote), except in a `build-config` release that announces it: `build-config` 3.0.4 changed PostgreSQL and HSQLDB rules (LUT-36234, LUT-36241, LUT-36242, LUT-36257, LUT-36258), which moves the checksums of the changesets they rewrite, so a PostgreSQL or HSQLDB database whose changesets were recorded with an earlier `build-config` (a Lutece 8 install, or a Lutece 7 database already taken over) must be reinstalled; a Lutece 7 database taken over with 3.0.4 or later is not concerned. For the same reason `ALTER TABLE ... MODIFY` (MySQL / MariaDB only) is not rewritten for HSQLDB nor PostgreSQL (except `MODIFY ... AUTO_INCREMENT` for PostgreSQL, a statement that never ran there): a changeset using it is declared `dbms:mariadb,mysql` and gets twins `dbms:postgresql` and `dbms:hsqldb` in the same file (the `dbms` attribute is not part of the checksum).

On PostgreSQL, the run sets `standard_conforming_strings` and `escape_string_warning` to `off` for its session and restores them at the end : the string literals are read as by MySQL (a backslash escapes the next character), as the Ant initialization does with `init_session_postgresql.sql`. In dry run mode, the output starts with the two `SET` statements.


# Script ordering: the runAfter header directive

The scripts of the core run first (create, init and upgrade), then the other SQL files in alphabetical path order: the core upgrade scripts (`sql/upgrade/`) would otherwise sort after `sql/plugins/`, and plugin scripts would run against a core schema not yet upgraded. When a plugin needs its scripts to run after those of another plugin (typically to insert rows into tables created by that other plugin), the historical workaround was to ship the SQL file directly in the other plugin's directory. This practice breaks version resolution: the inclusion of the file is then decided against the other plugin's version, never the owner's.

The `runAfter` header directive replaces this practice. Declare it in the leading comment block (before the first changeset) of any script of the plugin:

```sql
--liquibase formatted sql
--lutece runAfter:genericattributes
--changeset forms:init_db_generic_attributes_forms.sql
INSERT INTO genatt_entry_type (id_type, title, ...) VALUES (1, 'Radio button', ...);
```

All the scripts of the declaring plugin (here `forms`) are then ordered after all the scripts of the target plugin (here `genericattributes`), while the files physically stay in their owner's directory — so version resolution remains correct.

* The directive is plugin-scoped: one declaration in a single file is enough for the whole plugin.
* Directives chain to any depth: if A declares runAfter:B and B declares runAfter:C, the resulting order is C, then B, then A.
* Invalid directives (conflicting targets inside one plugin, unknown or script-less target, self reference, involvement of core, dependency cycles) are ignored with an ERROR log and the plugin keeps its natural position.

The ordering rules are implemented once, in `library-sql-utils` (`RunAfterOrdering`, version 2.1.0 and later), and shared with the Ant database initialization of `build-config` (target `all`, run by the `maven-antrun-plugin` configuration of `lutece-global-pom`): a database created by Ant, as on the integration builds, gets the same script order as a database created by liquibase at startup. The `specific` target of a manual `ant` does not apply the directive. A `prerun_db_*` file is never read for a directive: declare it in an ordinary script of the plugin.


# Pre-execution scripts: the reserved prerun_db file

Some one-shot fix-ups must be visible to the version resolution of the main liquibase run, or they are useless. Typical case, a plugin renamed between two releases: its SQL directory changes, so on an existing site the new component has no version in the datastore — it is treated as a fresh install, its update scripts are discarded, and the recorded version then jumps to the current release, so the discarded updates are never applied again. A migration script cannot help as long as it runs inside the main update: the inclusion decisions are already made when it executes.

A plugin may ship **one reserved liquibase formatted SQL file per component**, at a fixed path derived from the component name:

```
sql/plugins/<plugin>/plugin/prerun_db_<plugin>.sql
sql/plugins/<plugin>/modules/<module>/plugin/prerun_db_<plugin>-<module>.sql
```

All `prerun_db_*` files are executed in a preliminary liquibase update, before the main changelog is built and filtered, and are excluded from the main run. Since a formatted SQL file may hold several changesets, this file is the component's pre-execution mini-changelog: each release needing a fix-up appends a changeset to the same file. Changesets are recorded in `DATABASECHANGELOG`, run once, and support preconditions and `validCheckSum`.

Example — after the rename of a plugin from `oldname` to `newname`, `sql/plugins/newname/plugin/prerun_db_newname.sql`:

```sql
-- liquibase formatted sql
-- changeset newname:prerun-rename-oldname
-- preconditions onFail:MARK_RAN onError:MARK_RAN
-- precondition-sql-check expectedResult:1 SELECT COUNT(DISTINCT 1) FROM DATABASECHANGELOG WHERE FILENAME LIKE 'sql/plugins/oldname/%'
UPDATE core_datastore SET entity_key = REPLACE(entity_key,'core.plugins.status.oldname.','core.plugins.status.newname.') WHERE entity_key LIKE '%core.plugins.status.oldname.%';
UPDATE DATABASECHANGELOG SET FILENAME = REPLACE(FILENAME,'oldname','newname') WHERE FILENAME LIKE 'sql/plugins/oldname/%';
```

The `DATABASECHANGELOG` rewrite replaces the plugin name in the file names too (`create_db_oldname.sql`, `update_db_oldname-…`): a row keeping the former file name does not match the new script, which then runs again, for instance an update script of the installed snapshot version. The prerun script is mandatory for a rename : a renamed plugin shipped without it has no stored version under its new name and is installed as a new plugin, its create scripts included, and its update scripts up to the declared version are recorded as executed without running, so the changes they hold are never applied.


The installed version then survives the rename: the main run sees it and includes the proper upgrade scripts, and the already-executed changesets keep their identity under the new paths.

Authoring rules:

* Guard every changeset with preconditions failing to `MARK_RAN` both `onFail` and `onError`: the file runs on every database state, including an empty one at first install, where the precondition query itself may fail.
* Never modify the body of an executed changeset without declaring `validCheckSum:`.
* A fix-up already executed under another path on existing sites must, when moved into the reserved file, declare its original identity with `logicalFilePath:` on its changeset line.
* Execution order between `prerun_db_*` files is alphabetical by path; `runAfter` does not apply to the preliminary run, which is also skipped in migration mode.
* A `prerun_db_*` file at an unexpected location, misnamed, or owned by an undeclared component is a packaging fault, reported like an unresolved component (startup aborted when `liquibase.safeRun=true`).


# Upgrade scripts of a snapshot or unstable version

By default an update script runs when its target version is above the version installed in the datastore (`core.plugins.status.<plugin>.version`, `core.theme.status.<theme>.version`). With `liquibase.accept.snapshot.versions=true` (resp. `liquibase.accept.unstable.versions=true`), when the installed version is a snapshot (resp. alpha, beta, rc), the update scripts whose target equals the installed version are given to liquibase as well, which runs only the changesets missing from `DATABASECHANGELOG`. A changeset or an update script added during the development of 1.1.0-SNAPSHOT thus runs once on the databases already at 1.1.0-SNAPSHOT.

This only happens when `DATABASECHANGELOG` knows which update scripts the schema already holds :

* the last script run for the component was an update script (`lastRunScriptType=update`) ;
* or the run stored the version of the component while none was stored (fresh install, new plugin, run interrupted before storing the versions ; for the core, only when `DATABASECHANGELOG` records its create script), or the plugin takes over an existing database (first liquibase run, migration mode) whose datastore already records a version of the component, the sync then stopping at that version (and `upgradesSynced` being set only when it reaches the declared one) : the update scripts whose target is lower than or equal to the declared version are then marked as executed in `DATABASECHANGELOG` without being run (liquibase changelog sync, also written to the output in dry run mode), and the key `core.plugins.status.<plugin>.upgradesSynced` (`core.themes.status.<theme>.upgradesSynced`) is set to true. The create scripts are assumed to hold every upgrade up to the declared version : an update script they do not reflect is recorded, never applied. A database taken over without any recorded version, such as a v7 database (a v7 core records none), is not synchronized at all : the v7 → v8 upgrade scripts stay runnable when the takeover procedure sets the versions back.

A database created at a snapshot version by an earlier version of this plugin has neither : the update scripts of its installed version are not given to liquibase, as before (LUT-32093 : replaying them on a schema created at that version would apply them twice). They are reported at every startup by one WARN line per component ("… update file(s) of <component> <version> target its installed version … NOT included"). Procedure for such a database, once :

1. start normally, and read the WARN lines ;
2. apply by hand the changesets of the listed files that the schema lacks ;
3. start once with `liquibase.migration.mode=true` : every update script up to the declared versions is recorded as executed without running, and `upgradesSynced` is set. `upgradesSynced` is set only when the version the datastore records reaches the version the war declares : run this start with the war of the installed version. With a newer war, the update scripts between the two versions are neither run nor recorded, and `upgradesSynced` stays unset ;
4. set `liquibase.migration.mode` back to `false`.

A changeset added afterwards runs once. Never run step 3 before steps 1 and 2 : the changes the schema lacks would be recorded as executed and never applied. The `prerun_db` scripts are skipped during the start in migration mode (step 1 runs them). A component of such a database whose `lastRunScriptType` is already `update` (an update script with a target above the installed version ran) gets every update script of its installed version at the next startup, including those its create script already holds : check them before deploying, or apply the procedure above first.

Cautions for the takeover of a v7 database and for the procedure above :

* MySQL / MariaDB : the Ant initialization of Lutece 7 (`init_session_mysql.sql` of build-config 2.x : `SET default_storage_engine = MyISAM`) created every table with the MyISAM engine. The v8 upgrade scripts fail on them : a new InnoDB table cannot reference a MyISAM table (errno 150, `Foreign key constraint is incorrectly formed`), a unique key longer than 1000 bytes is refused. Step 0 of the takeover, before the first v8 start, application stopped and database backed up : the DBA converts them to InnoDB with the statements listed by `` SELECT CONCAT('ALTER TABLE `', table_name, '` ENGINE=InnoDB;') FROM information_schema.tables WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' AND engine = 'MyISAM' `` (each one rewrites its table : count the time on a large database). The conversion itself may fail on a table (an old FULLTEXT index, a key too long for InnoDB, an AUTO_INCREMENT column that is not the first column of a key) : the DBA fixes that table by hand and plays its statement again ; nothing is converted automatically. A takeover start (first liquibase run, migration mode) whose schema holds a MyISAM base table (any table of the schema, whatever its prefix) stops before any write (no `DATABASECHANGELOG`, no lock table, no datastore key), the way a failed changeset stops it, with a message giving the number of tables, the first ones and the query above ; a restart stops again until the tables are converted. `liquibase.accept.myisam.tables=true` lets such a start go on, with a WARN at every start where it is used : it does not make the takeover possible, it only moves the failure to the first upgrade script that adds a foreign key or a long unique key to a MyISAM table. Outside a takeover (a site already on v8), MyISAM tables only get a WARN. On an empty database, a server whose `default_storage_engine` is MyISAM gets a WARN : every table of the installation would be created with it. PostgreSQL and HSQLDB are not checked ;
* the starts in migration mode are safe, a single one as several in a row (a pod restarted during that start, a liveness probe, a second replica) : the versions a start in migration mode records are seen again by the next start, and within that same start when the core runs the initialization of the application a second time after a failure (AppInitListener.initializedServiceFallback : migration mode leaves the schema as it is, a plugin may fail to load on it). A start in migration mode that records the version of a component which had none also records it under `core.plugins.status.<plugin>.migrationModeVersion` (`core.themes.status.<theme>.…` for a theme), and a start in migration mode does not synchronize a component whose stored version is still that one (without this guard, as in 2.0.3-beta-01, a single start in migration mode marked every upgrade script as executed, the core v7 → v8 ones included). The core v7 → v8 scripts thus stay runnable at the next step. The WARN that reports it says whether a previous start or an earlier run of the same start recorded the version. A version set by hand afterwards (step takeover-1) differs from it and is synchronized up to the stored version as before ;
* in migration mode, a stored version that `PluginVersion` cannot parse (e.g. `4.0.2-beta-03-SNAPSHOT`) stops the start with the message naming the component and the version ;
* the core is synchronized without stored version only when `DATABASECHANGELOG` records its create script (`create_db_lutece_core.sql`). A plugin without stored version on a database where liquibase already ran still takes the new plugin path : its create scripts are included and its update scripts are recorded as executed up to the declared version. That is why the takeover procedure stores the versions of the plugins first.
* forms : rights to check after the takeover (nothing is granted by an upgrade script, LUT-36265). A v7 database has no RBAC right of a role on the global forms actions (resource type `GLOBAL_FORMS_ACTION`), only a `forms_manager` row with an empty resource id; the `super_admin` `*` / `*` row comes only with a fresh v8 install. Until the right is granted (back office, Roles management, role `super_admin` or `forms_manager`, resource type of the global forms actions, all resources, all permissions), nobody sees the button of the configuration of the multiview of the responses. An administrator created by the Ant initialization of Lutece 7 has no FORMS_* user right either (the v7 `init_core_forms.sql` deletes them without granting them): grant them in the back office (Users management, rights of the user), as on a real site.

From X-SNAPSHOT to the release X : at the first startup of the release the installed version is still X-SNAPSHOT, so the scripts of X added since the last snapshot startup run once (properties set to true). Once the release is installed, no script of its version runs again.

An upgrade script whose target version is above the version its component declares (for instance `update_db_blog_4.0.1-4.0.2.sql` shipped by a 4.0.1-beta-02) is a packaging fault : the inclusion decision does not change, but such a file is included at every start until the installed version reaches its target, and an unguarded changeset in it fails from the second start of a fresh install. Every start logs it by a WARN naming the file, the component, the target and the declared versions. Name an upgrade script after the release that ships it.

Authoring rule : never edit an executed changeset of an upgrade or prerun_db script, add a changeset. Once a changeset is in `DATABASECHANGELOG`, run or marked as executed, liquibase validates its checksum whenever its file is given to it, and editing its body in place stops the startup with a checksum error. To change such a script of the current snapshot, append a changeset to the file or add an update file.

The create and init scripts describe the current schema and may be edited : they are not given to liquibase once the version of the component is recorded. Write a new column in the `CREATE TABLE`, not in an `ALTER TABLE` at the end of the file, and write it in an upgrade script too, for the existing databases. Do not add `validCheckSum` for such a change.

Exception : when the version of a component is not recorded although its create script already ran (installation stopped before the versions were stored, version keys lost from the datastore), its create scripts are given again, and an edited one stops the startup with a checksum error. The core follows the same rule when liquibase created it. A core taken over from an existing database (its create script is not in `DATABASECHANGELOG`) is never given its create script. Finish an interrupted installation with the war that started it, then upgrade. When only the version keys were lost, put back the version really installed (`core.plugins.status.<plugin>.version`), then start. With `validCheckSum`, such a database would start without the new columns and without any error.


[Maven documentation and reports](https://dev.lutece.paris.fr/plugins/plugin-liquibase/)



 *generated by [xdoc2md](https://github.com/lutece-platform/tools-maven-xdoc2md-plugin) - do not edit directly.*