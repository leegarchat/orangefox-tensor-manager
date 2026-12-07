package com.orangefox.tensor.manager.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile
import com.orangefox.tensor.manager.AppPrefs
import com.orangefox.tensor.manager.R




data class PreparedAioEnv(
    val workDir: File,
    val installerBin: File,
    val payloadLz4: File,
    val modulesDir: File,
    val supportsStrip16k: Boolean,
    val deviceCodename: String,
    val activeSlot: String,
    val availableModuleLgz: File?,
    val detectedDeviceCodename: String = deviceCodename,
    val availableDeviceCodenames: List<String> = emptyList(),
    val moduleLgzByDevice: Map<String, File> = emptyMap(),
)

data class BackupEntry(
    val id: String,
    val file: File,
    val sourceSlot: String,
    val createdAtMs: Long,
    val formattedDate: String,
    val sizeBytes: Long,
    val device: String,
)

data class ExternalInstallItem(
    val id: String,
    val name: String,
    val file: File,
    val sizeBytes: Long,
    val isAioZip: Boolean,
    val isImg: Boolean,
    val importedAtMs: Long,
)

enum class TargetSlotOption(val cliValue: String, val slots: List<String>) {
    SlotA("a", listOf("a")),
    SlotB("b", listOf("b")),
    Both("both", listOf("a", "b")),
}

enum class VendorBootSourceMode {
    LiveSlot,
    CustomFile,
}

enum class InstallDestinationMode {
    FlashToBlock,
    SaveToDownloads,
}

enum class LayoutTypeOption(val cliFlag: String, val title: String) {
    TypeA("", "Type A (Classic recovery fragment)"),
    TypeB("var1", "Type B (var1 — all-in-platform)"),
    TypeC("var2", "Type C (var2 — payload-only platform)"),
}

enum class TouchModuleMode {
    Auto,
    CustomFile,
    None,
}

data class AioInstallConfig(
    val sourceMode: VendorBootSourceMode = VendorBootSourceMode.LiveSlot,
    val customSourceImg: File? = null,
    val destinationMode: InstallDestinationMode = InstallDestinationMode.FlashToBlock,
    val targetSlot: TargetSlotOption = TargetSlotOption.Both,
    val strip16k: Boolean = false,
    val saveBackupBeforeFlash: Boolean = true,
    val touchMode: TouchModuleMode = TouchModuleMode.Auto,
    val customTouchLgz: File? = null,
    val minFreeMb: Int = 10,
    val layoutType: LayoutTypeOption = LayoutTypeOption.TypeA,
    val overrideDeviceCodename: String? = null,
)

sealed interface InstallRunOutcome {
    data class Success(
        val flashedSlots: List<String>,
        val savedDownloadsPaths: List<String>,
        val logs: List<String>,
    ) : InstallRunOutcome

    data class SpaceTightError(
        val message: String,
        val supportsStrip16k: Boolean,
        val logs: List<String>,
    ) : InstallRunOutcome

    data class Failure(
        val message: String,
        val logs: List<String>,
    ) : InstallRunOutcome
}

object RootInstallerEngine {
    @Volatile
    private var cachedAioKey: String? = null
    @Volatile
    private var cachedAioEnv: PreparedAioEnv? = null

    fun invalidatePreparedAioCache() {
        cachedAioKey = null
        cachedAioEnv = null
    }

    suspend fun checkRootAccess(): Boolean = withContext(Dispatchers.IO) {
        val (rc, out) = runRootCommand("id", timeoutSec = 15)
        rc == 0 && out.contains("uid=0")
    }

    internal fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    internal fun readSystemProp(key: String): String {
        return try {
            val proc = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
            runCatching { proc.outputStream.close() }
            val out = proc.inputStream.bufferedReader().use { it.readText().trim() }
            proc.waitFor(5, TimeUnit.SECONDS)
            out
        } catch (_: Exception) {
            ""
        }
    }

    internal fun readActiveSlotSuffix(): String {
        val raw = readSystemProp("ro.boot.slot_suffix").removePrefix("_").lowercase(Locale.US)
        return if (raw == "b") "b" else "a"
    }

    /**
     * Single root-command executor with immediate stdin close and a hard timeout.
     */
    internal fun runRootCommand(cmd: String, timeoutSec: Long = 120): Pair<Int, String> {
        var proc: Process? = null
        var reader: Thread? = null
        return try {
            proc = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val p = proc
            // Close stdin immediately so no binary inside su waits for input
            runCatching { p.outputStream.close() }
            val sb = StringBuilder()
            reader = Thread({
                try {
                    p.inputStream.bufferedReader().use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            synchronized(sb) { sb.appendLine(line) }
                        }
                    }
                } catch (_: Exception) {
                }
            }, "runRoot-reader").apply { isDaemon = true; start() }
            val finished = try {
                p.waitFor(timeoutSec, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!finished) {
                p.destroyForcibly()
                reader.join(2000)
                return -1 to "su timeout after ${timeoutSec}s"
            }
            reader.join(5000)
            val result = synchronized(sb) { sb.toString().trim() }
            p.exitValue() to result
        } catch (e: Exception) {
            -1 to (e.message ?: "su execution error")
        } finally {
            if (proc != null && proc.isAlive) runCatching { proc.destroyForcibly() }
            runCatching { proc?.inputStream?.close() }
            runCatching { proc?.errorStream?.close() }
            runCatching { reader?.join(500) }
        }
    }

    suspend fun getDeviceOverview(): Pair<String, String> = withContext(Dispatchers.IO) {
        val dev = resolveDeviceCodename().ifEmpty { "pixel" }
        val slot = readActiveSlotSuffix()
        dev to slot
    }

    /** Global Settings key acting as a test-settings gate. Enable via:
     *  `adb shell settings put global ofox.manager.test.settings 1` */
    const val TEST_SETTINGS_GLOBAL_KEY = "ofox.manager.test.settings"

    /** Test-only switch (Settings → Test section): pretend autodetect is broken. */
    @Volatile
    var emulateBrokenDevice: Boolean = false

    /** True when the global gate allows showing the test section. */
    fun isTestSettingsEnabled(context: Context): Boolean {
        val raw = runCatching {
            android.provider.Settings.Global.getString(
                context.contentResolver,
                TEST_SETTINGS_GLOBAL_KEY,
            )
        }.getOrNull()?.trim()?.lowercase(Locale.US) ?: return false
        return raw == "1" || raw == "true"
    }

    /**
     * Multi-prop autodetection chain for #12: stock props are reliable,
     * but custom ROMs/GSI often leave ro.product.device as generic_arm64.
     * First non-generic value wins; otherwise first non-blank value.
     */
    fun resolveDeviceCodename(): String {
        if (emulateBrokenDevice) return "generic_arm64"
        val keys = listOf(
            "ro.product.device",
            "ro.build.product",
            "ro.product.system.device",
            "ro.product.vendor.device",
            "ro.product.odm.device",
            "ro.product.product.device",
            "ro.product.board",
        )
        val values = keys.map { readSystemProp(it).trim() }
        values.firstOrNull { it.isNotBlank() && !isUnreliableDeviceCodename(it) }?.let { return it }
        values.firstOrNull { it.isNotBlank() }?.let { return it }
        val suVal = runRootCommand(
            "getprop ro.product.device; getprop ro.build.product; getprop ro.product.system.device",
            timeoutSec = 10,
        ).second.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() } ?: ""
        return suVal
    }

    /** generic/emulator/synthetic values that must trigger manual-choice fallback. */
    fun isUnreliableDeviceCodename(codename: String): Boolean {
        if (codename.isBlank()) return true
        val low = codename.lowercase(Locale.US)
        if (low == "pixel" || low == "unknown") return true
        return low.startsWith("generic") ||
            low.startsWith("gsi") ||
            low.startsWith("emulator") ||
            low.startsWith("sdk") ||
            low == "arm64" ||
            low == "aosp"
    }

    /**
     * Installs the manager APK via root: copies it to /data/local/tmp
     * (the system pm cannot see the app's private cache) and runs `pm install -r`.
     * Returns null on success or an error message.
     */
    suspend fun installApkViaRoot(
        context: Context,
        apkFile: File,
        onLog: (String) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        if (!apkFile.isFile || apkFile.length() == 0L) {
            return@withContext context.getString(R.string.install_raw_no_file)
        }
        val staged = File("/data/local/tmp/ofox_manager_update.apk")
        val (cpRc, cpOut) = runRootCommand(
            "cp ${shQuote(apkFile.absolutePath)} ${shQuote(staged.absolutePath)} && chmod 644 ${shQuote(staged.absolutePath)}",
            timeoutSec = 60,
        )
        if (cpRc != 0 || !staged.isFile) {
            return@withContext "cp: $cpOut"
        }
        val (rc, out) = runRootCommand(
            "pm install -r ${shQuote(staged.absolutePath)}",
            timeoutSec = 180,
        )
        runRootCommand("rm -f ${shQuote(staged.absolutePath)}", timeoutSec = 15)
        onLog(out)
        if (rc == 0 && out.contains("Success", ignoreCase = true)) {
            return@withContext null
        }
        return@withContext out.ifBlank { "pm exit $rc" }
    }

    suspend fun rebootToRecovery(): Boolean = withContext(Dispatchers.IO) {
        val (rc, _) = runRootCommand("reboot recovery || setprop sys.powerctl reboot,recovery")
        rc == 0
    }

    fun getBackupsDir(context: Context): File =
        File(context.filesDir, "vendor_boot_backups").apply { mkdirs() }

    fun getImportedDir(context: Context): File =
        File(context.filesDir, "imported_installers").apply { mkdirs() }

    private const val DEFAULT_VENDOR_BOOT_PART_SIZE = 67_108_864L // 64 MiB

    /**
     * Pads the output patched .img with zeros (0x00) up to the exact block-device size (64 MB).
     */
    private fun padImageWithZerosToSize(context: Context, imgFile: File, targetSizeBytes: Long, onLog: (String) -> Unit): Boolean {
        if (!imgFile.isFile || targetSizeBytes <= 0L) return true
        val currentSize = imgFile.length()
        if (currentSize >= targetSizeBytes) return true

        // The output file was created by bootsmasher under root — reclaim access for the app process.
        runRootCommand("chmod 666 ${shQuote(imgFile.absolutePath)}")
        return try {
            java.io.RandomAccessFile(imgFile, "rw").use { raf ->
                raf.setLength(targetSizeBytes)
            }
            onLog(
                context.getString(
                    R.string.log_pad_image,
                    imgFile.name,
                    String.format(Locale.US, "%.1f", currentSize / 1048576.0),
                    String.format(Locale.US, "%.1f", targetSizeBytes / 1048576.0),
                    targetSizeBytes,
                )
            )
            true
        } catch (e: Exception) {
            onLog(context.getString(R.string.log_pad_failed, imgFile.name, e.message ?: ""))
            false
        }
    }

    /**
     * Checks whether the current build's ELF binary contains a flag substring (e.g. "--strip-16k").
     */
    private fun binaryContainsFlag(binFile: File, flag: String): Boolean {
        return try {
            val needle = flag.toByteArray(Charsets.UTF_8)
            val bytes = binFile.readBytes()
            if (needle.isEmpty() || bytes.size < needle.size) return false
            outer@ for (i in 0..bytes.size - needle.size) {
                for (j in needle.indices) {
                    if (bytes[i + j] != needle[j]) continue@outer
                }
                return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    fun loadBackups(context: Context): List<BackupEntry> {
        val dir = getBackupsDir(context)
        val metaFiles = dir.listFiles { f -> f.name.endsWith(".json") } ?: return emptyList()
        val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())
        return metaFiles.mapNotNull { mf ->
            try {
                val o = JSONObject(mf.readText())
                val imgFile = File(dir, o.getString("fileName"))
                if (!imgFile.isFile || imgFile.length() == 0L) return@mapNotNull null
                val ts = o.optLong("createdAtMs", imgFile.lastModified())
                BackupEntry(
                    id = o.optString("id", imgFile.nameWithoutExtension),
                    file = imgFile,
                    sourceSlot = o.optString("sourceSlot", "a"),
                    createdAtMs = ts,
                    formattedDate = fmt.format(Date(ts)),
                    sizeBytes = imgFile.length(),
                    device = o.optString("device", ""),
                )
            } catch (_: Exception) {
                null
            }
        }.sortedByDescending { it.createdAtMs }
    }

    /**
     * Deletes all app files: imported installers, backups,
     * unpacked environments, release download cache, and inspector cache.
     * Leaves settings (AppPrefs) and the docs cache untouched.
     */
    fun wipeAllAppFiles(context: Context) {
        getImportedDir(context).listFiles()?.forEach { it.deleteRecursively() }
        getBackupsDir(context).listFiles()?.forEach { it.delete() }
        File(context.filesDir, "installer_work").deleteRecursively()
        File(context.filesDir, "inspector_bin").deleteRecursively()
        File(context.filesDir, "recovery_slot_cache.json").delete()
        File(context.cacheDir, "images").deleteRecursively()
        context.cacheDir.listFiles()?.forEach { f ->
            val n = f.name
            val low = n.lowercase()
            if (n.startsWith("slot_inspect_") || n.startsWith("verify_raw_") ||
                n.startsWith("Picked_vendor_boot_") || n.startsWith("picked_touch_") ||
                n.endsWith(".part") ||
                (n.contains("__") && (low.endsWith(".zip") || low.endsWith(".img") || low.endsWith(".lz4")))
            ) {
                f.deleteRecursively()
            }
        }
        invalidatePreparedAioCache()
    }

    fun deleteBackup(context: Context, entry: BackupEntry) {
        val dir = getBackupsDir(context)
        entry.file.delete()
        File(dir, "${entry.id}.json").delete()
    }

    fun loadImportedItems(context: Context): List<ExternalInstallItem> {
        val dir = getImportedDir(context)
        val files = dir.listFiles { f ->
            f.isFile && (f.name.endsWith(".zip", true) || f.name.endsWith(".img", true))
        } ?: return emptyList()
        return files.map { f ->
            val low = f.name.lowercase()
            ExternalInstallItem(
                id = f.name,
                name = f.name,
                file = f,
                sizeBytes = f.length(),
                isAioZip = low.endsWith(".zip"),
                isImg = low.endsWith(".img"),
                importedAtMs = f.lastModified(),
            )
        }.sortedByDescending { it.importedAtMs }
    }

    suspend fun createSlotBackup(
        context: Context,
        slot: String,
        device: String,
        onLog: (String) -> Unit,
    ): BackupEntry? = withContext(Dispatchers.IO) {
        val dir = getBackupsDir(context)
        val ts = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
        val id = "backup_${stamp}_slot_$slot"
        val imgFile = File(dir, "$id.img")
        val blockPath = "/dev/block/by-name/vendor_boot_$slot"

        onLog(context.getString(R.string.log_backup_slot, slot, blockPath))
        val (rc, out) = runRootCommand("dd if=$blockPath of=${shQuote(imgFile.absolutePath)} bs=1048576")
        if (rc != 0 || !imgFile.isFile || imgFile.length() == 0L) {
            onLog(context.getString(R.string.log_backup_slot_fail, slot, out))
            imgFile.delete()
            return@withContext null
        }

        val meta = JSONObject().apply {
            put("id", id)
            put("fileName", imgFile.name)
            put("sourceSlot", slot)
            put("createdAtMs", ts)
            put("device", device)
        }
        File(dir, "$id.json").writeText(meta.toString())
        val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())
        onLog(
            context.getString(
                R.string.log_backup_saved,
                slot,
                String.format(Locale.US, "%.1f", imgFile.length() / 1048576.0),
            )
        )
        BackupEntry(
            id = id,
            file = imgFile,
            sourceSlot = slot,
            createdAtMs = ts,
            formattedDate = fmt.format(Date(ts)),
            sizeBytes = imgFile.length(),
            device = device,
        )
    }

    suspend fun prepareAioEnvironment(
        context: Context,
        zipFile: File,
        onStep: (stepTitle: String, stepSubtitle: String, progress: Float?) -> Unit,
    ): Result<PreparedAioEnv> = withContext(Dispatchers.IO) {
        try {
            val (deviceCodename, activeSlot) = getDeviceOverview()
            val cacheKey = "${zipFile.absolutePath}:${zipFile.length()}:${zipFile.lastModified()}:$deviceCodename:$activeSlot"
            val existing = cachedAioEnv
            if (cachedAioKey == cacheKey &&
                existing != null &&
                existing.workDir.isDirectory &&
                existing.installerBin.isFile &&
                existing.payloadLz4.isFile
            ) {
                return@withContext Result.success(existing)
            }

            // Remove the old shared binary cache (if left over from previous versions)
            File(context.filesDir, "shared_installer_bin").deleteRecursively()

            // Fully clean the work directory before unpacking the specific build
            val rootWorkDir = File(context.filesDir, "installer_work")
            runRootCommand("rm -rf ${shQuote(rootWorkDir.absolutePath)}")
            rootWorkDir.deleteRecursively()
            val workDir = File(rootWorkDir, "current_build").apply { mkdirs() }

            onStep(
                context.getString(R.string.unpack_step_extract_title),
                context.getString(R.string.unpack_step_extract_sub, zipFile.name),
                0.15f,
            )

            ZipFile(zipFile).use { zf ->
                val entries = zf.entries().toList()
                val total = entries.size.coerceAtLeast(1)
                entries.forEachIndexed { idx, entry ->
                    if (entry.isDirectory) return@forEachIndexed
                    val name = entry.name.removePrefix("./")
                    val low = name.lowercase()
                    // Skip only Windows/macOS desktop binaries
                    if (low.endsWith(".exe") || low.endsWith(".dll") || low.contains("macos") || low.contains("windows")) {
                        return@forEachIndexed
                    }
                    val outFile = File(workDir, name)
                    if (!outFile.canonicalPath.startsWith(workDir.canonicalPath)) return@forEachIndexed
                    outFile.parentFile?.mkdirs()

                    zf.getInputStream(entry).use { ins ->
                        outFile.outputStream().use { outs -> ins.copyTo(outs) }
                    }
                    onStep(
                        context.getString(R.string.unpack_step_extract_title),
                        context.getString(R.string.unpack_step_extract_sub, name.substringAfterLast('/')),
                        0.15f + 0.35f * ((idx + 1).toFloat() / total),
                    )
                }
            }

            // Look for the payload (*.lz4) inside the unpacked build
            val finalPayload = workDir.walkTopDown().firstOrNull { f ->
                f.isFile && f.name.endsWith(".lz4", ignoreCase = true)
            } ?: return@withContext Result.failure(
                IllegalStateException(context.getString(R.string.unpack_err_no_payload))
            )

            // Look for bin.lgz inside the current build
            val binLgzFile = workDir.walkTopDown().firstOrNull { f ->
                f.isFile && f.name.equals("bin.lgz", ignoreCase = true)
            }

            if (binLgzFile != null) {
                onStep(
                    context.getString(R.string.unpack_step_lgz_title),
                    context.getString(R.string.unpack_step_lgz_sub),
                    0.65f,
                )
                val decoder = workDir.walkTopDown().firstOrNull { f ->
                    f.isFile && f.name.startsWith("lgz-lean-linux-", ignoreCase = true) &&
                        (f.name.endsWith("arm64", true) || f.name.endsWith("aarch64", true))
                } ?: return@withContext Result.failure(
                    IllegalStateException(context.getString(R.string.unpack_err_no_decoder))
                )

                decoder.setExecutable(true, false)
                runRootCommand("chmod 755 ${shQuote(decoder.absolutePath)}")
                val cmd = "${shQuote(decoder.absolutePath)} decompress ${shQuote(binLgzFile.absolutePath)} ${shQuote(workDir.absolutePath)}"
                val (rc, out) = runRootCommand(cmd)
                if (rc != 0) {
                    return@withContext Result.failure(
                        IllegalStateException(context.getString(R.string.unpack_err_lgz_failed, out))
                    )
                }
            }

            // Look for the installer binary strictly inside the unpacked folder of THIS build only
            val allFiles = workDir.walkTopDown().filter { it.isFile }.toList()
            val resolvedBin = allFiles.firstOrNull { it.name == "install-small-linux-arm64" }
                ?: allFiles.firstOrNull { it.name == "install-linux-arm64" }
                ?: allFiles.firstOrNull {
                    it.name.startsWith("install-") &&
                        (it.name.endsWith("linux-arm64") || it.name.endsWith("linux-aarch64"))
                }
                ?: return@withContext Result.failure(
                    IllegalStateException(context.getString(R.string.unpack_err_no_binary))
                )

            // Look for the touch module <device>.lgz and the modules folder strictly inside the current build.
            // Supported pool is derived from the bundle itself: every <codename>.lgz is a supported device.
            val moduleLgzByDevice: Map<String, File> = allFiles
                .filter { f ->
                    f.isFile && f.name.endsWith(".lgz", ignoreCase = true) &&
                        !f.name.equals("bin.lgz", ignoreCase = true) &&
                        !f.name.startsWith("lgz-lean", ignoreCase = true)
                }
                .groupBy { it.nameWithoutExtension.lowercase(Locale.US) }
                .mapValues { (_, files) -> files.first() }
            val availableDeviceCodenames = moduleLgzByDevice.keys.sorted()
            val deviceModule = moduleLgzByDevice[deviceCodename.lowercase(Locale.US)]
                ?: allFiles.firstOrNull { f ->
                    f.name.equals("$deviceCodename.lgz", ignoreCase = true)
                }
            val modulesDir = deviceModule?.parentFile
                ?: workDir.walkTopDown().firstOrNull { it.isDirectory && it.name == "modules" }
                ?: File(workDir, "bin/modules")

            onStep(
                context.getString(R.string.unpack_step_check_title),
                context.getString(R.string.unpack_step_check_sub),
                0.9f,
            )
            resolvedBin.setExecutable(true, false)
            runRootCommand("chmod 755 ${shQuote(resolvedBin.absolutePath)}")
            val (_, helpOut) = runRootCommand("${shQuote(resolvedBin.absolutePath)} install --help")
            val (_, expandOut) = runRootCommand("${shQuote(resolvedBin.absolutePath)} install --expand")
            val supportsStrip16k = helpOut.contains("--strip-16k") ||
                expandOut.contains("--strip-16k") ||
                binaryContainsFlag(resolvedBin, "--strip-16k")

            onStep(
                context.getString(R.string.unpack_step_done_title),
                context.getString(R.string.unpack_step_done_sub),
                1f,
            )
            val prepared = PreparedAioEnv(
                workDir = workDir,
                installerBin = resolvedBin,
                payloadLz4 = finalPayload,
                modulesDir = modulesDir,
                supportsStrip16k = supportsStrip16k,
                deviceCodename = deviceCodename,
                activeSlot = activeSlot,
                availableModuleLgz = deviceModule,
                detectedDeviceCodename = deviceCodename,
                availableDeviceCodenames = availableDeviceCodenames,
                moduleLgzByDevice = moduleLgzByDevice,
            )
            cachedAioKey = cacheKey
            cachedAioEnv = prepared
            Result.success(prepared)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun executeAioInstall(
        context: Context,
        env: PreparedAioEnv,
        config: AioInstallConfig,
        onLog: (String) -> Unit,
    ): InstallRunOutcome = withContext(Dispatchers.IO) {
        val logs = mutableListOf<String>()
        fun log(msg: String) {
            logs.add(msg)
            onLog(msg)
        }

        val slotsToProcess = if (config.sourceMode == VendorBootSourceMode.CustomFile) {
            listOf("file")
        } else {
            config.targetSlot.slots
        }

        // Manual override from advanced options (#12): still validated against the bundle pool.
        val effectiveDevice = config.overrideDeviceCodename?.trim()?.takeIf { it.isNotEmpty() }
            ?: env.deviceCodename
        if (effectiveDevice.isNotEmpty() && env.availableDeviceCodenames.isNotEmpty() &&
            env.availableDeviceCodenames.none { it.equals(effectiveDevice, ignoreCase = true) }
        ) {
            return@withContext InstallRunOutcome.Failure(
                context.getString(R.string.install_device_not_in_bundle, effectiveDevice),
                logs,
            )
        }
        val effectiveModuleLgz = env.moduleLgzByDevice[effectiveDevice.lowercase(Locale.US)]
            ?: env.availableModuleLgz

        val stagedOutputs = mutableMapOf<String, File>()

        for (slot in slotsToProcess) {
            val inputImg = File(env.workDir, "input_$slot.img")
            val outputImg = File(env.workDir, "patched_vendor_boot_$slot.img")
            val logFile = File(env.workDir, "install_$slot.log")
            outputImg.delete()

            val partitionSize: Long = if (config.sourceMode == VendorBootSourceMode.CustomFile) {
                val src = config.customSourceImg
                if (src == null || !src.isFile) {
                    return@withContext InstallRunOutcome.Failure(
                        context.getString(R.string.install_dl_no_source),
                        logs,
                    )
                }
                src.copyTo(inputImg, overwrite = true)
                val (_, bszOut) = runRootCommand("blockdev --getsize64 /dev/block/by-name/vendor_boot_a")
                bszOut.toLongOrNull()?.takeIf { it > 0L } ?: 67108864L
            } else {
                val blockPath = "/dev/block/by-name/vendor_boot_$slot"
                log(context.getString(R.string.log_reading_block, blockPath))
                val (ddRc, ddOut) = runRootCommand("dd if=$blockPath of=${shQuote(inputImg.absolutePath)} bs=1048576")
                if (ddRc != 0 || !inputImg.isFile || inputImg.length() == 0L) {
                    return@withContext InstallRunOutcome.Failure(
                        context.getString(R.string.install_dl_read_failed, blockPath, ddOut),
                        logs,
                    )
                }
                val (_, bszOut) = runRootCommand("blockdev --getsize64 $blockPath")
                bszOut.toLongOrNull()?.takeIf { it > 0L } ?: inputImg.length().coerceAtLeast(67108864L)
            }

            val cmdBuilder = StringBuilder().apply {
                append("${shQuote(env.installerBin.absolutePath)} install --file")
                append(" -i ${shQuote(inputImg.absolutePath)}")
                append(" -c ${shQuote(env.payloadLz4.absolutePath)}")
                append(" -o ${shQuote(outputImg.absolutePath)}")
                append(" --log ${shQuote(logFile.absolutePath)}")
                if (effectiveDevice.isNotEmpty()) {
                    append(" --device $effectiveDevice")
                }
                if (config.layoutType.cliFlag.isNotEmpty()) {
                    append(" --recovery-is-platform ${config.layoutType.cliFlag}")
                }
                when (config.touchMode) {
                    TouchModuleMode.Auto -> effectiveModuleLgz?.let {
                        append(" --inject-lgz ${shQuote(it.absolutePath)}")
                    }
                    TouchModuleMode.CustomFile -> config.customTouchLgz?.let {
                        append(" --inject-lgz ${shQuote(it.absolutePath)}")
                    }
                    TouchModuleMode.None -> {}
                }
                append(" --partition-size $partitionSize")
                append(" --min-free-mb ${config.minFreeMb}")
                if (config.strip16k && env.supportsStrip16k) {
                    append(" --strip-16k")
                }
            }

            log(context.getString(R.string.log_building_slot, slot))
            val (rc, cliOut) = runRootCommand(cmdBuilder.toString())
            val fullReport = buildString {
                append(cliOut)
                if (logFile.isFile) {
                    append("\n")
                    append(logFile.readText())
                }
            }
            cliOut.lines().filter { it.isNotBlank() }.forEach { log("  $it") }

            if (rc != 0 || !outputImg.isFile) {
                val isSpaceIssue = fullReport.contains("DOES NOT FIT", ignoreCase = true) ||
                    fullReport.contains("free left", ignoreCase = true) ||
                    fullReport.contains("--strip-16k", ignoreCase = true) ||
                    fullReport.contains("BELOW", ignoreCase = true)

                if (isSpaceIssue) {
                    return@withContext InstallRunOutcome.SpaceTightError(
                        message = context.getString(R.string.install_space_message),
                        supportsStrip16k = env.supportsStrip16k,
                        logs = logs,
                    )
                }
                return@withContext InstallRunOutcome.Failure(
                    message = context.getString(R.string.install_build_failed, slot, rc),
                    logs = logs,
                )
            }
            // Pad the patched image with zeros up to exactly the block-device size (64 MB)
            val targetPadSize = if (partitionSize > 0L) partitionSize else DEFAULT_VENDOR_BOOT_PART_SIZE
            if (!padImageWithZerosToSize(context, outputImg, targetPadSize, ::log)) {
                return@withContext InstallRunOutcome.Failure(
                    message = context.getString(R.string.install_pad_failed, outputImg.name),
                    logs = logs,
                )
            }
            stagedOutputs[slot] = outputImg
        }

        if (config.destinationMode == InstallDestinationMode.SaveToDownloads) {
            val savedPaths = mutableListOf<String>()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            for ((slot, file) in stagedOutputs) {
                val outName = "patched_vendor_boot_${slot}_$stamp.img"
                val path = copyFileToPublicDownloads(context, file, outName)
                savedPaths.add(path)
                log(context.getString(R.string.log_saved_to, path))
            }
            return@withContext InstallRunOutcome.Success(
                flashedSlots = emptyList(),
                savedDownloadsPaths = savedPaths,
                logs = logs,
            )
        }

        val flashed = mutableListOf<String>()
        for (slot in config.targetSlot.slots) {
            val stagedFile = stagedOutputs[slot] ?: stagedOutputs.values.first()
            val errMsg = flashAndVerifySlot(
                context = context,
                slot = slot,
                deviceCodename = effectiveDevice,
                imageFile = stagedFile,
                saveBackupBeforeFlash = config.saveBackupBeforeFlash,
                checkPartitionSize = false,
                onLog = ::log,
            )
            if (errMsg != null) {
                return@withContext InstallRunOutcome.Failure(message = errMsg, logs = logs)
            }
            log(context.getString(R.string.log_slot_flashed_ok, slot))
            flashed.add(slot)
        }

        InstallRunOutcome.Success(
            flashedSlots = flashed,
            savedDownloadsPaths = emptyList(),
            logs = logs,
        )
    }

    /**
     * Shared atomic single-slot flash step:
     * optional backup -> size check -> ro/rw unlock -> dd with fsync -> streaming cmp verification.
     * Returns null on success or a localized error message.
     */
    private suspend fun flashAndVerifySlot(
        context: Context,
        slot: String,
        deviceCodename: String,
        imageFile: File,
        saveBackupBeforeFlash: Boolean,
        checkPartitionSize: Boolean,
        onLog: (String) -> Unit,
    ): String? {
        if (saveBackupBeforeFlash) {
            val backup = createSlotBackup(context, slot, deviceCodename, onLog)
            if (backup == null) {
                return context.getString(R.string.install_backup_before_fail, slot)
            }
        }

        val blockPath = "/dev/block/by-name/vendor_boot_$slot"
        if (checkPartitionSize) {
            val (_, bszOut) = runRootCommand("blockdev --getsize64 $blockPath", timeoutSec = 15)
            val partSize = bszOut.toLongOrNull()?.takeIf { it > 0L } ?: DEFAULT_VENDOR_BOOT_PART_SIZE
            if (imageFile.length() > partSize) {
                return context.getString(R.string.install_raw_too_big, imageFile.length(), partSize)
            }
        }

        onLog(context.getString(R.string.log_setrw, blockPath))
        runRootCommand("blockdev --setrw $blockPath", timeoutSec = 15)

        onLog(context.getString(R.string.log_writing_image, blockPath))
        val (flashRc, flashOut) = runRootCommand(
            "dd if=${shQuote(imageFile.absolutePath)} of=$blockPath bs=1048576 conv=fsync",
            timeoutSec = 90,
        )
        if (flashRc != 0) {
            return context.getString(R.string.install_dl_flash_failed, blockPath, flashOut)
        }

        val sizeBytes = imageFile.length()
        val (verifyRc, _) = runRootCommand(
            "head -c $sizeBytes $blockPath | cmp -s - ${shQuote(imageFile.absolutePath)}",
            timeoutSec = 60,
        )
        if (verifyRc != 0) {
            return context.getString(R.string.install_dl_verify_failed, slot)
        }
        return null
    }

    suspend fun flashRawImage(
        context: Context,
        imageFile: File,
        targetSlot: TargetSlotOption,
        isBackupRestore: Boolean,
        saveBackupBeforeFlash: Boolean,
        onLog: (String) -> Unit,
    ): InstallRunOutcome = withContext(Dispatchers.IO) {
        val logs = mutableListOf<String>()
        fun log(msg: String) {
            logs.add(msg)
            onLog(msg)
        }

        if (!imageFile.isFile || imageFile.length() == 0L) {
            return@withContext InstallRunOutcome.Failure(
                context.getString(R.string.install_raw_no_file),
                logs,
            )
        }

        val (deviceCodename, _) = getDeviceOverview()
        val flashed = mutableListOf<String>()

        for (slot in targetSlot.slots) {
            val errMsg = flashAndVerifySlot(
                context = context,
                slot = slot,
                deviceCodename = deviceCodename,
                imageFile = imageFile,
                saveBackupBeforeFlash = !isBackupRestore && saveBackupBeforeFlash,
                checkPartitionSize = true,
                onLog = ::log,
            )
            if (errMsg != null) {
                return@withContext InstallRunOutcome.Failure(errMsg, logs)
            }
            log(context.getString(R.string.log_slot_written_ok, slot))
            flashed.add(slot)
        }

        InstallRunOutcome.Success(
            flashedSlots = flashed,
            savedDownloadsPaths = emptyList(),
            logs = logs,
        )
    }
}
