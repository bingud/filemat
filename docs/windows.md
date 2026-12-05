# Filemat on Windows (beta)

Tested on Windows 10 22H2 and Windows 11, x64. The ARM64 zip and Windows Server are untested.

## Install

1. Download `filemat-<version>-windows-x64.zip`, or `-arm64.zip` for Windows on ARM.
2. Right-click the zip, choose **Properties** and tick **Unblock**. The zip isn't signed, so otherwise Windows asks "The publisher could not be verified" on every start.
3. Unzip it anywhere, for example to `C:\Apps\filemat`. Java can't start from a path with letters your Windows language doesn't cover (Chinese on an English Windows, for example).
4. Run `filemat.cmd` as a normal user, not as administrator, and open `http://localhost:8080`.

The zip includes Java 21 and FFmpeg. Nothing is installed: no service, registry entries or firewall rules. Arguments go to Filemat, for example `filemat.cmd --server.port=9090`.

The plain `filemat.jar` from the releases also runs with your own Java 21 (`java -jar filemat.jar`). Video previews then need `ffmpeg.exe` on `PATH` or in `FM_FFMPEG_PATH`.

## Permissions

Filemat can read and change what the account running it can, and warns when that is an administrator or SYSTEM. To give the account a folder it can't open, run this in an administrator window (`M` is modify, `RX` read-only):

```
icacls "D:\Shared" /grant "%USERNAME%:(OI)(CI)M"
```

## Data folder

`%LOCALAPPDATA%\Filemat` holds the database, the setup code, logs (`logs\filemat.log`), uploads and the thumbnail cache. Set `FM_DATA_DIR` to use another folder on a local drive (SQLite can corrupt a database on a network share). A data folder Filemat creates is limited to your account, SYSTEM and Administrators; for an existing one, Filemat warns when other accounts can open it.

## Configuration

Filemat uses environment variables, as on Linux ([full list](/docs/configuration.md)). Folder lists are separated with `;` on Windows: `C:\Private;D:\Backups`. Set them under **Environment Variables** in the system settings, with `setx`, or in a script:

```bat
@echo off
set "FM_HIDDEN_FOLDER_PATHS=C:\Private;D:\Backups"
call "C:\Apps\filemat\filemat.cmd"
```

`FM_FFMPEG_PATH` picks the `ffmpeg.exe` for video previews (default: the one in the zip, otherwise `PATH`). **Admin → System** shows whether previews work.

## Starting with Windows

There is no service mode yet. In Task Scheduler, choose **Create Task**:

- **General:** the account that runs Filemat. Choose **Run whether user is logged on or not** to start before anyone logs in. Don't tick **Run with highest privileges**.
- **Triggers:** **At log on** or **At startup**.
- **Actions:** start `C:\Apps\filemat\filemat.cmd`, with **Start in** set to `C:\Apps\filemat`.
- **Settings:** untick **Stop the task if it runs longer than 3 days**.

Without a logged-on user there is no console window; read `logs\filemat.log` instead. A standard account also needs the **Log on as a batch job** right (`secpol.msc` → Local Policies → User Rights Assignment). Without it the task never starts, and Task Scheduler only says it hasn't run yet.

## Network and firewall

On the first start, Windows asks whether "OpenJDK Platform binary" may accept connections. For access from other devices, allow **Private networks** only. If the prompt was dismissed, Windows blocks Java without asking again. Remove the block in an administrator PowerShell and start Filemat again:

```powershell
Get-NetFirewallRule -DisplayName java.exe | Remove-NetFirewallRule
```

Or add a rule yourself:

```powershell
New-NetFirewallRule -DisplayName "Filemat" -Direction Inbound -Protocol TCP -LocalPort 8080 -Action Allow -Profile Private
```

Behind a reverse proxy, set `FM_TRUSTED_PROXIES` to its address (`127.0.0.1` on the same PC). Otherwise all users share the proxy's rate limits.

## Troubleshooting

- **Port 8080 can't be used:** Hyper-V, WSL and Docker reserve port ranges (`netsh int ipv4 show excludedportrange protocol=tcp`). Use another port: `filemat.cmd --server.port=9090` or `SERVER_PORT=9090`.
- **"Missing permission" in Documents, Desktop or Pictures:** Defender's Controlled folder access may be blocking Java. Allow `jre\bin\java.exe` from the Filemat folder under **Windows Security → Ransomware protection → Allow an app through Controlled folder access**.
- **"Windows system calls don't work":** AppLocker or WDAC blocks the JNA DLL in the data folder's `native\`. Allow it, or point JNA at an allowed folder with `set "JAVA_TOOL_OPTIONS=-Djna.tmpdir=C:\Apps\filemat\native"`.
- **Slow uploads or thumbnails:** exclude the data folder from Defender scanning. Don't exclude the folders you share.

## Upgrading and backups

Stop Filemat, unzip the new version and start its `filemat.cmd`. Keep the old folder until the new version works. The data folder stays where it is, and before a database migration Filemat backs up the database there (the three newest backups are kept).

To back up, stop Filemat and copy the data folder, or copy the database while it runs:

```
sqlite3 "%LOCALAPPDATA%\Filemat\filemat-server.db" "VACUUM INTO 'D:\Backups\filemat-server.db'"
```

Don't copy `filemat-server.db` on its own while Filemat runs: the newest changes are still in `filemat-server.db-wal`.

## How Windows files behave

- Delete is permanent; files don't go to the Recycle Bin.
- Names are case-insensitive. Names Windows can't store are refused: `<>:"/\|?*`, a trailing dot or space, and device names such as `CON` or `NUL.txt`.
- Read-only files can't be edited, overwritten or deleted until you remove the attribute in Explorer.
- A file open in another program, or being downloaded, can't be overwritten; Filemat says it is in use.
- Symbolic links, junctions and mount points aren't followed unless `FM_FOLLOW_SYMBOLIC_LINKS=true`.
- Exposed and hidden folders must be given by their real path, not through a link or an 8.3 short name (`C:\Users\JOHNSM~1`).
- `$Recycle.Bin`, `System Volume Information`, `pagefile.sys`, `hiberfil.sys` and `swapfile.sys` in a drive's top folder are always hidden.
- When part of a folder can't be moved (a file in use, for example), the rest is moved and the folder ends up in both places.

## Known limitations

- Network shares and mapped drives aren't supported. `subst` drives are.
- On FAT32 and exFAT drives, permissions follow the path, so a file renamed outside Filemat loses them.
- When a drive's letter changes, its folders are no longer exposed. Expose them again under the new letter.
- Copying a case-sensitive folder, or moving one to another drive, needs Full control (`F`) of the destination.
- OneDrive online-only files get no thumbnails, so browsing doesn't download them.
- A database can't move between Linux and Windows, because it stores full paths.
- No service mode, installer or Recycle Bin yet.
