# Technical Details

## Application Paths

The data folder is `FM_DATA_DIR`, or by default `/var/lib/filemat` on Linux and `%LOCALAPPDATA%\Filemat` on Windows.

| Linux | Windows | Description |
| --- | --- | --- |
| `/var/lib/filemat` | `%LOCALAPPDATA%\Filemat` | Application data folder |
| `<data folder>/filemat-server.db` | same | SQLite database file |
| `<data folder>/filemat-server.db-wal`, `-shm` | same | SQLite's WAL files, while Filemat runs (part of the database) |
| `<data folder>/setup-code.txt` | same | Initial setup code file |
| `<data folder>/auth-code.txt` | same | Sensitive action auth code file |
| `/var/cache/filemat` | `<data folder>\cache\thumbnails` | Default thumbnail cache folder |
| `/tmp/filemat` | `<data folder>\uploads` | Default upload folder |
| (stdout only) | `<data folder>\logs\filemat.log` | Console output, rotated at 10 MB, 9 older files kept |
| - | `<data folder>\native` | DLLs of JNA (Windows system calls) and SQLite |

## Server

| Property | Value |
| --- | --- |
| Default port | `8080` |
| API prefix | `/api/v1/` |
| Database | SQLite |
| ORM | Spring Data JDBC |

## Authentication

| Property | Value |
| --- | --- |
| Type | Cookie-based session tokens |
| Auth cookie | `filemat-auth-token` |
| Token max age | ~1 year (31,557,600 seconds) |
| Cookie security | `HttpOnly`, `SameSite=Lax`, and `Secure` when the browser uses HTTPS (directly, or through a proxy in `FM_TRUSTED_PROXIES`) |
| Content URL cookies | `__Host-filemat-content-token` and its partitioned copy `__Host-filemat-content-token-p`, set on the content host only (HTTPS, 1 hour, `SameSite=None`) |

## Password Hashing

Algorithm: **Argon2**

| Parameter | Value |
| --- | --- |
| Salt length | 16 bytes |
| Hash length | 32 bytes |
| Parallelism | 2 |
| Memory | 64 MB (65,536 KB) |
| Iterations | 5 |

At most 2 to 4 hashes run at once (one per processor, `BoundedPasswordEncoder`), since each takes 64 MB. A login, password change or share password that waits more than 5 s for a slot gets 429.

## File Upload

| Property | Value |
| --- | --- |
| Protocol | TUS (resumable uploads) |
| Endpoint | `/api/v1/file/upload` |
| Storage | Uploads in progress are kept in the `.filemat-uploads` folder inside the upload folder. Anything else in the upload folder is never touched. |