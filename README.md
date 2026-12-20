# github-release-updater-android

Tiny reusable **GitHub Releases in-app updater** for Android apps.

Checks the latest GitHub release, compares versions, downloads the APK, and launches the system installer. No backend needed — just publish releases on GitHub.

Used in [CleanBar](https://github.com/sachinmandawi/CleanBar).

## What it does

- `checkForUpdate(currentVersion)` → fetches `releases/latest` from GitHub and tells you if a newer version exists (+ APK download URL + notes + size).
- `downloadApk(...)` → downloads the release APK to cache with `0f..1f` progress callback.
- `downloadApkWithProgress(...)` → throttled byte progress callback on the main thread (deletes partial files on error/cancel).
- `installApk(...)` → installs via `FileProvider` + system package installer.
- `formatReleaseNotes(raw)` → converts Markdown release notes into clean bulleted text.
- `extractReleaseBullets(raw)` → parses Markdown release notes into clean bullet strings for `WhatsNewDialog`.
- `isNewerVersion(latest, current)` → simple semver-ish compare (`1.10.0 > 1.9.0`).
- `UpdateAvailableDialog`, `UpdateDownloadDialog` & `WhatsNewDialog` → drop-in Compose cards for **Update Available**, **Downloading / Ready / Failed**, and simple post-update **What's New**. No `material-icons-extended` dependency needed.

## Setup

### 1. Copy the files

Copy [`GitHubReleaseUpdater.kt`](src/main/java/com/sachinmandawi/updater/GitHubReleaseUpdater.kt) into your app (change package if you want).

Optional (ready-made Compose UI dialogs): also copy [`UpdateDialogs.kt`](src/main/java/com/sachinmandawi/updater/UpdateDialogs.kt).

### 2. Manifest

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />

<application ...>
    <provider
        android:name="androidx.core.content.FileProvider"
        android:authorities="${applicationId}.fileprovider"
        android:exported="false"
        android:grantUriPermissions="true">
        <meta-data
            android:name="android.support.FILE_PROVIDER_PATHS"
            android:resource="@xml/file_paths" />
    </provider>
</application>
```

### 3. `res/xml/file_paths.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<paths>
    <cache-path name="updates" path="updates/" />
</paths>
```

### 4. Use it

```kotlin
val updater = GitHubReleaseUpdater(owner = "yourname", repo = "YourApp")

scope.launch {
    val result = updater.checkForUpdate(BuildConfig.VERSION_NAME)
    result.onSuccess { info ->
        if (info.hasUpdate) {
            // show update card/dialog with info.latestVersion
        }
    }
}
```

Download + install (headless):

```kotlin
scope.launch {
    val file = updater.downloadApk(context, info.downloadUrl, fileName = "yourapp-update.apk") { progress ->
        // 0f..1f
    }.getOrThrow()

    updater.installApk(
        context = context,
        apkFile = file,
        fileProviderAuthority = "${context.packageName}.fileprovider"
    )
}
```

### 5. Drop-in Compose Dialogs (`UpdateDialogs.kt`)

```kotlin
val updater = remember { GitHubReleaseUpdater(owner = "yourname", repo = "YourApp") }
val scope = rememberCoroutineScope()
var updateState by remember { mutableStateOf<UpdateDialogState>(UpdateDialogState.Hidden) }
var downloadJob by remember { mutableStateOf<Job?>(null) }

val colors = UpdateDialogColors.fromColorScheme(
    scheme = MaterialTheme.colorScheme,
    isDark = isSystemInDarkTheme()
) // Or use UpdateDialogColors.SakuraLight / UpdateDialogColors.Dark

fun startDownload(update: GitHubReleaseUpdater.UpdateInfo) {
    if (update.downloadUrl.isBlank()) {
        // Fallback to release page in browser if no .apk asset exists
        openUrl(update.htmlUrl)
        updateState = UpdateDialogState.Hidden
        return
    }
    downloadJob?.cancel()
    updateState = UpdateDialogState.Downloading(update)
    downloadJob = scope.launch {
        val res = updater.downloadApkWithProgress(
            context = context,
            downloadUrl = update.downloadUrl,
            fileName = "yourapp-update.apk"
        ) { done, total ->
            updateState = UpdateDialogState.Downloading(update, done, total)
        }
        res.onSuccess { file ->
            updateState = UpdateDialogState.Ready(update, file)
        }.onFailure { err ->
            if (err !is CancellationException) {
                updateState = UpdateDialogState.Failed(
                    update = update,
                    message = err.message ?: "Connection dropped. Check internet and retry."
                )
            }
        }
    }
}

when (val st = updateState) {
    is UpdateDialogState.Available -> UpdateAvailableDialog(
        currentVersion = BuildConfig.VERSION_NAME,
        update = st.update,
        appName = "YourApp",
        colors = colors,
        onDismiss = { updateState = UpdateDialogState.Hidden },
        onDownload = { startDownload(st.update) }
    )
    is UpdateDialogState.Downloading,
    is UpdateDialogState.Ready,
    is UpdateDialogState.Failed -> UpdateDownloadDialog(
        currentVersion = BuildConfig.VERSION_NAME,
        state = st,
        appName = "YourApp",
        colors = colors,
        onCancel = {
            downloadJob?.cancel()
            updateState = UpdateDialogState.Hidden
        },
        onInstall = { apk ->
            updater.installApk(context, apk, "${context.packageName}.fileprovider")
        },
        onRetry = {
            val failed = st as? UpdateDialogState.Failed ?: return@UpdateDownloadDialog
            startDownload(failed.update)
        },
        onOpenBrowser = { url ->
            updateState = UpdateDialogState.Hidden
            openUrl(url)
        },
        onDismiss = { updateState = UpdateDialogState.Hidden }
    )
    UpdateDialogState.Hidden -> Unit
}
```

## Auto-check on app open (24h cooldown)

```kotlin
LaunchedEffect(Unit) {
    val now = System.currentTimeMillis()
    val last = prefs.getLong("last_update_check_ms", 0L)
    if (now - last < 24L * 60 * 60 * 1000L) return@LaunchedEffect

    updater.checkForUpdate(BuildConfig.VERSION_NAME).onSuccess { info ->
        prefs.edit().putLong("last_update_check_ms", System.currentTimeMillis()).apply()
        if (info.hasUpdate) showUpdateCard(info)
    }
}
```

## Notes

- Expects the latest release to contain an `.apk` asset.
- Version compare is numeric dot-segments (`v` prefix ignored).
- Download uses cache dir; install goes through the system installer (user confirms).
- For private repos you'd need to add auth headers (not included).

## License

MIT

## Show "What's new" after install (first open only)

```kotlin
LaunchedEffect(Unit) {
    val current = BuildConfig.VERSION_NAME
    val seen = prefs.getString("last_seen_whats_new_version", null)

    // Fresh install: mark as seen, no popup.
    if (seen == null) {
        prefs.edit().putString("last_seen_whats_new_version", current).apply()
        return@LaunchedEffect
    }
    // Already seen this version.
    if (seen == current) return@LaunchedEffect

    val rawNotes = updater.getReleaseNotes(current).getOrNull()?.releaseNotes.orEmpty()
    val bullets = GitHubReleaseUpdater.extractReleaseBullets(rawNotes)
    prefs.edit().putString("last_seen_whats_new_version", current).apply() // mark seen even if fetch fails
    if (bullets.isNotEmpty()) {
        whatsNewBullets = bullets
    }
}

whatsNewBullets?.let { bullets ->
    WhatsNewDialog(
        version = BuildConfig.VERSION_NAME,
        notes = bullets,
        colors = colors,
        onDismiss = { whatsNewBullets = null }
    )
}
```
