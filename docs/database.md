
# Database details

Spring Data adapter for SQLite: `org.komamitsu:spring-data-sqlite`

Data file: `filemat-server.db` in the data folder. It runs in WAL mode with a 5 s busy timeout (`Props.databaseUrl`), so while Filemat runs SQLite keeps `filemat-server.db-wal` and `filemat-server.db-shm` next to it. They are part of the database: a copy of the `.db` file alone, made while Filemat runs, misses the newest changes. `VACUUM INTO` makes a complete copy. The data folder is `FM_DATA_DIR`, or by default `/var/lib/filemat` on Linux and `%LOCALAPPDATA%\Filemat` on Windows.


## Schema

The newest schema is [`sqlite-schema.sql`](</server/src/main/resources/sqlite-schema.sql>) in the Spring resources folder. A new database is made from it.
An existing database gets each change through a Flyway migration (see [Migrations](#migrations)). The tables below show the schema after all migrations.


> PK: Primary Key  
UQ: Unique  
FK: Foreign Key  
NULLABLE: Field can be null  

#### `users` table
Column | type | attributes | detail
--- | --- | --- | ---
user_id | text | PK |  
email | text | UQ |  
username | text | UQ |  
password | text | |  
mfa_totp_secret | text | NULLABLE |  
mfa_totp_status | integer | |  
mfa_totp_codes | text | NULLABLE |  
mfa_totp_required | integer | | added in V2
created_date | integer | |  
last_login_date | integer | NULLABLE |  
is_banned | integer | |  
home_folder_path | text | NULLABLE | API path, added in V6

#### `role` table
Column | type | attributes | detail
--- | --- | --- | ---
role_id | text | PK |  
name | text | |  
created_date | integer | |  
permissions | text | | JSON int array for system permission enums

#### `permissions` table
Column | type | attributes | detail
--- | --- | --- | ---
permission_id | text | PK |  
permission_type | integer | |  
entity_id | text | FK |  
user_id | text | FK, NULLABLE |  
role_id | text | FK, NULLABLE |  
permissions | text | | JSON int array for file permission enums
created_date | integer | |  

#### `files` table
Column | type | attributes | detail
--- | --- | --- | ---
entity_id | text | PK |  
path | text | UQ, NULLABLE | API path (`/a/b`, `C:/a/b` on Windows). Null when the file is gone (orphaned entity)
is_filesystem_supported | integer | | whether `file_key` is stable on the file's volume. False on FAT, exFAT and network volumes, and for the extra paths of a hard-linked file
owner_user_id | text | FK, NULLABLE | set to null when the user is deleted (V8)
path_key | text | UQ, NULLABLE | lookup key of `path`, added in V9. Equal to `path` on Linux; on Windows names are upper-cased unless their folder is case-sensitive
file_key | text | UQ, NULLABLE | identity of the file, added in V9: `posix:<dev>:<ino>` or `win:<volumeSerial>:<fileId>`. Null on unsupported volumes and while the file is missing

#### `auth_token` table
Column | type | attributes | detail
--- | --- | --- | ---
auth_token | text | PK |  
user_id | text | FK |  
created_date | integer | |  
user_agent | text | |  
max_age | integer | |  

#### `log` table
Column | type | attributes | detail
--- | --- | --- | ---
log_id | integer | PK |  
level | integer | |  
type | integer | |  
action | integer | |  
created_date | integer | | indexed (V9), the log page sorts by it
description | text | |  
message | text | |  
initiator_user_id | text | NULLABLE | no foreign key since V9: a deleted user's rows stay as they are, with their ID
initiator_ip | text | NULLABLE |  
target_id | text | NULLABLE |  
metadata | text | NULLABLE | JSON object; each value at most 256 characters (what a request sent, such as a typed username or User-Agent)

#### `settings` table
Column | type | attributes | detail
--- | --- | --- | ---
name | text | PK |  
value | text | |  
created_date | integer | |  

#### `shared_files` table
Column | type | attributes | detail
--- | --- | --- | ---
share_id | text | PK |  
file_id | text | FK |  
user_id | text | FK |  
created_date | integer | |  
max_age | integer | |  
is_password | integer | |  
password | text | NULLABLE |  
pathname | text | NULLABLE | added in V3

#### `user_roles` table
Column | type | attributes | detail
--- | --- | --- | ---
role_id | text | PK, FK |  
user_id | text | PK, FK |  
created_date | integer | |  

#### `folder_visibility` table
Column | type | attributes | detail
--- | --- | --- | ---
path | text | PK |  
is_exposed | integer | |  
created_date | integer | |  

#### `saved_files` table
Column | type | attributes | detail
--- | --- | --- | ---
user_id | text | PK |  
path | text | PK |  
created_date | integer | |

## Migrations

At startup `DatabaseSetup.initialize_setUpSchema` runs, then Flyway (`DatabaseSetup.runFlywayMigrations`):
- **A new database** (no tables yet): Flyway marks it as being at the newest migration version (a baseline), then `sqlite-schema.sql` creates the tables in one transaction. No migration runs on it.
- **An existing database below V9** (every release up to 1.63.0-beta) first runs `sqlite-schema-legacy.sql` (all `CREATE ... IF NOT EXISTS`), the schema file as those versions ran it on each start. Those versions relied on it to create tables added later (`saved_files` has no migration). The file is frozen: never change it. Then the pending migrations run.
- **An existing database at V9 or newer** runs only the pending migrations.
- A database with tables but no Flyway history (from before Flyway) is baselined at version 1 (`baselineOnMigrate`), so every migration runs.

**Every schema change goes in a new migration and in `sqlite-schema.sql`.** `MigrationChainTest` compares a new database with older ones after their migrations (tables, columns, `STRICT`, foreign keys, indexes): the schema when Flyway came in (`src/test/resources/schema/sqlite-schema-fa7bad1.sql`), the legacy file, and a database from before Flyway. A migration missing from `sqlite-schema.sql` fails it.
Before pending migrations run on an existing database, the server copies it to `filemat-server.db.v<current version>-<date>.bak` next to it (`VACUUM INTO`), as private as the database. Only the three newest backups are kept.

Migrations are Kotlin classes in [`server/src/main/kotlin/db/migration`](</server/src/main/kotlin/db/migration>), named `V<number>__<description>`.
They extend `Migration` (`MigrationUtil.kt`): override `execute()` for one SQL statement or `run(st)` for anything more.

Version | Change
--- | ---
V2 | `users.mfa_totp_required`
V3 | `shared_files.pathname`
V4 | adds the "manage all file shares" permission to roles that have every admin permission
V5 | drops `files.follow_symlinks` if it exists
V6 | `users.home_folder_path`
V7 | adds the "change own home folder" permission to the default user and admin roles
V8 | rebuilds `saved_files` and `files` with the foreign keys used when a user is deleted (`files.owner_user_id` is set to null)
V9 | `files.path_key` and `files.file_key`, each with a unique index. Drops `files.inode` and its index. `path_key`: Linux copies `path`; Windows computes the keys from the folders' case-sensitivity flags. `file_key` is filled for every entity whose file exists. Rebuilds `log` without the foreign key on `initiator_user_id` (it had `ON DELETE CASCADE`, so deleting a user deleted their audit trail), and indexes `log.created_date`. Lowercases the domain of `users.email`, leaving an address that would then equal another account's as it was

Rules for a new migration:
- Until the next release, a change goes into the migration that is already new since the last release (V9 since 1.63.0-beta), not into another one. Its class name stays: Flyway refuses to start when a migration it already ran on a database changes its description. Databases made by unreleased builds at that version don't get the added part: start them fresh.
- After a release, use the next free number on `main`.
- Copy the change into `sqlite-schema.sql`, so a new database gets it without the migration.
- Make it safe to run on a database that already has the change (check `PRAGMA table_info` before `ADD COLUMN`, use `IF NOT EXISTS`), like V2, V5 and V9.
- It must run on Linux and Windows. Code that reads the filesystem must not fail on paths that don't exist there.
- SQLite can't change a primary key or foreign key in place. Rebuild the table (create `<table>_new`, copy, drop, rename), and turn off `canExecuteInTransaction` and `PRAGMA foreign_keys` around it, like V8, when other tables reference it. A table nothing references (`log` in V9) can be rebuilt in Flyway's transaction.
- Update the tables above.

### Path keys on Windows
On Windows `files.path_key` depends on the per-folder case-sensitive flag (`fsutil file setCaseSensitiveInfo`), which can change while the server is stopped.
So every start on Windows recomputes the keys after the migrations (`DatabaseSetup.initialize_rebuildPathKeys`, `PathKeyRebuild`).
When two entities end up with the same key, the older one keeps it and the newer one is orphaned (its `path` and `path_key` become null).

### File keys
An entity follows its file by `files.file_key` (`FileIdentity`): when a file is moved or renamed outside Filemat, the entity (with its permissions and shares) finds it again by key.
A key changes on copy, on a move to another volume (Filemat reads the key again after its own moves) and when an editor saves by writing a new file and renaming it.
On Linux the device number can change between boots for some filesystems (btrfs subvolumes, overlay). The entity then takes the new key the next time its path is opened.
Hard links share a key. The older entity keeps it and the other paths follow their path only.
