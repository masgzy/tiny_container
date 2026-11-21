// ContainerMainViewModel.kt -- This file is part of tiny_container.
//
// Copyright (C) 2026 Caten Hu
//
// Tiny Container is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published
// by the Free Software Foundation, either version 3 of the License,
// or any later version.
//
// Tiny Container is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty
// of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
// See the GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see http://www.gnu.org/licenses/.

package com.fct.tc4.ui.page

import android.app.Application
import android.content.Intent
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.termux.x11.CmdEntryPointService
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fct.tc4.TinyAudio
import com.fct.tc4.TinyMicrophone
import com.fct.tc4.R
import com.fct.tc4.TinyIpp
import com.fct.tc4.TinyStorage
import com.fct.tc4.ui.misc.ConfigManager
import com.fct.tc4.ui.misc.Global
import com.fct.tc4.ui.misc.UpdateChecker
import com.fct.tc4.ui.misc.UpdateResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.BindException
import java.net.DatagramSocket
import java.net.ServerSocket

sealed interface GuiNavigationEvent {
    data class OpenWebView(val link: String) : GuiNavigationEvent
    data class OpenAvnc(
        val link: String,
        val adaptToScreenSize: Boolean,
        val scaleRatio: Double,
        val useUnixSocket: Boolean
    ) : GuiNavigationEvent
    data object OpenX11 : GuiNavigationEvent
}

class ContainerMainViewModel(
    application: Application,
    private val code: String
) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ContainerMainVM"
    }

    /** 是否启动过 X server（避免未启动时就发送 ACTION_STOP 导致创建 :xserver 进程） */
    private var xserverStarted = false

    private lateinit var config: Map<String, Any>

    private val _configState = MutableStateFlow<Map<String, Any>?>(null)
    val configState: StateFlow<Map<String, Any>?> = _configState.asStateFlow()

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _navigationEvents = MutableSharedFlow<GuiNavigationEvent>(extraBufferCapacity = 64)
    val navigationEvents: SharedFlow<GuiNavigationEvent> = _navigationEvents.asSharedFlow()

    private val _updateEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val updateEvent: SharedFlow<String> = _updateEvent.asSharedFlow()

    init {
        viewModelScope.launch {
            val loaded = ConfigManager.load(code)
            if (loaded == null) {
                _errorMessage.value = getApplication<Application>().getString(R.string.tc4_container_config_lost, code)
                _isInitialized.value = true
                return@launch
            }
            config = loaded
            _configState.value = config
            setupEnvironment()
            withContext(Dispatchers.IO) {
                launchContainer()
            }
            _isInitialized.value = true

            // 自动检测更新
            if (Global.autoCheckUpdate) {
                viewModelScope.launch(Dispatchers.IO) {
                    when (val result = UpdateChecker.check(getApplication())) {
                        is UpdateResult.NewVersion -> _updateEvent.tryEmit(result.version)
                        else -> {}
                    }
                }
            }

            // 检查是否有待执行的捷径命令
            if (code == com.fct.tc4.ui.main.MainViewModel.pendingCommandCode) {
                val cmd = com.fct.tc4.ui.main.MainViewModel.pendingCommandText
                if (cmd != null) {
                    delay(2000)
                    Global.sendCommand(cmd)
                }
                com.fct.tc4.ui.main.MainViewModel.clearPendingCommand()
            }
        }
    }

    fun exitContainer() {
        Global.onSessionSignal9 = null // 主动退出，不触发 signal 9 跳转
        stopContainerServices()
        stopContainerSession()
        Global.newSession()
        Global.setupEnvironment()
        Global.sendCommand("rm ${getApplication<Application>().filesDir}/boot_${code}.sh")
        val merged = collectEnabledOptions()
        for (cmd in merged.postEndHostCommands) {
            Global.sendCommand(cmd)
        }
    }

    /**
     * 重启容器：结束当前会话与相关服务后，重新走一遍启动流程。
     * 与「关机」的区别是不返回管理页，且不执行 post_end_host_command
     * （重启即重新开始，环境由 launchContainer 重新收集；避免在临时会话
     * 之间反复切换导致命令丢失）。
     */
    fun restartContainer() {
        viewModelScope.launch {
            Global.onSessionSignal9 = null
            stopContainerServices()
            stopContainerSession()
            // 给旧进程组一点时间完全退出，避免端口/套接字残留
            delay(1000)
            // 清理残留的 VNC Unix 套接字，避免新的 VNC 服务端 bind 失败
            File(getApplication<Application>().filesDir, "tmp/.tiny.vnc").delete()
            Global.terminalSession?.finishIfRunning()
            newTerminalSession()
            Global.setupEnvironment()
            Global.sendCommand("rm ${getApplication<Application>().filesDir}/boot_${code}.sh")
            setupContainerEnvironment()
            withContext(Dispatchers.IO) {
                launchContainer()
            }
        }
    }

    /** 结束容器相关的前台服务（X server / 音频 / 打印 / 麦克风 / 外置存储） */
    private fun stopContainerServices() {
        killXServer()
        TinyAudio.stop()
        TinyMicrophone.stop()
        TinyIpp.stop()
        TinyStorage.stop()
    }

    /** 向当前会话的进程组发送 SIGQUIT，结束容器（会话可能已退出，忽略异常） */
    private fun stopContainerSession() {
        val pid = Global.terminalSession?.pid ?: 0
        if (pid > 0) {
            try {
                Os.kill(-pid, OsConstants.SIGQUIT)
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun enterGui() {
        viewModelScope.launch {
            val features = config["feature"] as? List<Map<String, Any>> ?: emptyList()
            for (feature in features) {
                val type = feature["type"] as? String ?: continue
                if (feature["enabled"] as? Boolean != true) continue
                when (type) {
                    "webview" -> {
                        val link = feature["link"] as? String ?: return@launch
                        _navigationEvents.tryEmit(GuiNavigationEvent.OpenWebView(link))
                    }
                    "avnc" -> {
                        val link = feature["link"] as? String ?: return@launch
                        val adaptToScreenSize = feature["adapt_to_screen_size"] as? Boolean ?: return@launch
                        val scaleRatio = (feature["scale_ratio"] as? Number)?.toDouble() ?: return@launch
                        val useUnixSocket = feature["use_unix_socket"] as? Boolean ?: true
                        _navigationEvents.tryEmit(GuiNavigationEvent.OpenAvnc(link, adaptToScreenSize, scaleRatio, useUnixSocket))
                    }
                    "x11" -> {
                        _navigationEvents.tryEmit(GuiNavigationEvent.OpenX11)
                    }
                }
            }
        }
    }

    private fun setupEnvironment() {
        Global.terminalSession?.finishIfRunning()
        newTerminalSession()
        setupContainerEnvironment()
    }

    /** 新建终端会话并注册 signal 9 回调（会话被杀时跳转 Signal9Activity） */
    private fun newTerminalSession() {
        Global.newSession(onFinished = { exitCode ->
            if (exitCode == -9) {
                Global.onSessionSignal9?.invoke()
            }
        })
        Global.onSessionSignal9 = {
            val intent = Intent(getApplication(), Signal9Activity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            getApplication<Application>().startActivity(intent)
        }
    }

    /** 在当前会话中导出容器相关环境变量与 proot 软链接 */
    private fun setupContainerEnvironment() {
        val app = getApplication<Application>()
        Global.setupEnvironment()
        val containerDir = "${app.dataDir.absolutePath}/$code"
        Global.sendCommand("export CONTAINER_DIR=$containerDir")
        val prootVariant = if (Global.useLegacyProot) "proot-classic" else "proot-latest"
        Global.sendCommand(
            "ln -sf ${app.filesDir.absolutePath}/applib/lib__bin__${prootVariant}__.so" +
            " ${app.filesDir.absolutePath}/bootstrap/bin/proot"
        )
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun launchContainer() {

        val merged = collectEnabledOptions()
        // 处理 lstat-cache feature：解析路径，生成 --assured-path= 参数
        merged.args.addAll(collectLstatCacheArgs())
        // 处理 storage feature：生成 --tiny-storage 和初始 --bind= 参数
        collectStorageArgs(merged.args)
        for (cmd in merged.preStartHostCommands) {
            Global.sendCommand(cmd)
        }

        val bootCmd = config["boot_command"] as? String
        if (bootCmd == null) {
            _errorMessage.value = getApplication<Application>().getString(R.string.tc4_container_missing_boot_cmd, code)
            return
        }
        val resolvedBootCmd = sanitizeKernelRelease(bootCmd)
            .replace("\$EXTRA_ARGS", merged.args.joinToString(" "))
            .replace("\$EXTRA_PATH", merged.path.joinToString(":"))
            .replace("\$EXTRA_LD_LIBRARY_PATH", merged.ldLibraryPath.joinToString(":"))
            .replace("\$EXTRA_LD_PRELOAD", merged.ldPreload.joinToString(" "))
            .replace("\$EXTRA_ENV", merged.env.joinToString(" "))

        // 写入临时脚本文件，绕过 PTY 单行 4096 字节限制
        val bootScript = File("${getApplication<Application>().filesDir}/boot_${code}.sh")
        bootScript.writeText("exec $resolvedBootCmd")
        Global.sendCommand("source ${bootScript.absolutePath}")

        for (cmd in merged.postStartContainerCommands) {
            Global.sendCommand(cmd)
        }

        // 实验性功能：systema（systemd 兼容层）支持，在容器内拉起
        if (isExperimentalFeatureEnabled(ExperimentalFeatures.SYSTEMA)) {
            Global.sendCommand(buildSystemaStartCommand())
        }

        launchEnabledFeature()
    }

    /**
     * 净化 boot_command 中 proot 的 --kernel-release 参数。
     * 部分容器镜像（如基于 proot-distro 的 Debian 13 XFCE）把 uname -a 的完整输出
     * （含空格，如 "Linux localhost 6.17.0-PRoot-Distro #1 SMP PREEMPT_DYNAMIC ..."）
     * 传给了该参数，导致容器内 uname -r 返回带空格的字符串，
     * 而 Debian 13 的 libc6 preinst 等脚本会以算术方式解析 uname -r 的版本号，
     * 遇到空格即报错，造成 apt upgrade 失败（libc6 留在 broken 状态）。
     * 因此这里只保留参数值中形如 x.y.z 的版本号字段，如 "6.17.0-PRoot-Distro"。
     * 参考：https://github.com/Cateners/tiny_container/issues/621
     */
    private fun sanitizeKernelRelease(bootCommand: String): String {
        val releaseRegex = Regex("""--kernel-release=(?:"([^"]*)"|'([^']*)'|(\S+))""")
        val versionTokenRegex = Regex("""\d+(\.\d+)+.*""")
        return releaseRegex.replace(bootCommand) { match ->
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2].ifEmpty { match.groupValues[3] } }
            val tokens = raw.trim().split(Regex("\\s+"))
            val release = tokens.firstOrNull { it.matches(versionTokenRegex) } ?: tokens.first()
            val escaped = release.replace("\\", "\\\\").replace("$", "\\$").replace("\"", "\\\"")
            "--kernel-release=\"$escaped\""
        }
    }

    // ===================== 图形界面处理 =====================

    @Suppress("UNCHECKED_CAST")
    private suspend fun launchEnabledFeature() {
        val features = config["feature"] as? List<Map<String, Any>> ?: emptyList()
        for (feature in features) {
            val type = feature["type"] as? String ?: continue
            if (feature["enabled"] as? Boolean != true) continue
            when (type) {
                "audio" -> {
                    TinyAudio.start()
                }
                "print" -> {
                    TinyIpp.start()
                }
                "storage" -> {
                    TinyStorage.start()
                }
                "webview" -> {
                    if (!Global.autoLaunchGui) continue
                    val link = feature["link"] as? String ?: continue
                    val command = feature["command"] as? String ?: continue
                    Global.sendCommand(command)
                    val port = extractPort(link)
                    Log.d(TAG, "webview: link=$link port=$port waiting for port...")
                    if (port == null) continue
                    if (!waitForPort(port)) {
                        Log.e(TAG, "webview: port=$port not ready, giving up")
                        continue
                    }
                    _navigationEvents.tryEmit(GuiNavigationEvent.OpenWebView(link))
                }
                "avnc" -> {
                    if (!Global.autoLaunchGui) continue
                    val link = feature["link"] as? String ?: continue
                    val command = feature["command"] as? String ?: continue
                    val adaptToScreenSize = feature["adapt_to_screen_size"] as? Boolean ?: continue
                    val scaleRatio = (feature["scale_ratio"] as? Number)?.toDouble() ?: continue
                    val useUnixSocket = feature["use_unix_socket"] as? Boolean ?: true
                    if (useUnixSocket) {
                        Global.sendCommand(command)
                        if (!waitForFile("${getApplication<Application>().filesDir}/tmp/.tiny.vnc")) {
                            continue
                        }
                    } else {
                        val port = extractPort(link)
                        Log.d(TAG, "avnc: link=$link port=$port waiting for port...")
                        if (port == null) continue
                        // 开关关闭时把服务端命令适配为监听 TCP 端口，否则服务端
                        // 仍只监听 Unix 套接字，下方等待的 TCP 端口永远无法就绪
                        val (adaptedCommand, keepsUnixSocket) = adaptVncCommandForTcp(command, port)
                        Global.sendCommand(adaptedCommand)
                        if (!waitForPort(port)) {
                            Log.e(TAG, "avnc: port=$port not ready, giving up")
                            continue
                        }
                        // 适配后通常仍保留 -rfbunixpath（镜像命令要等套接字文件
                        // 出现才会执行 startxfce4 启动桌面），这里继续等待它，
                        // 确保打开 VNC 时桌面已就绪；自定义命令不含该参数时跳过
                        if (keepsUnixSocket) {
                            waitForFile("${getApplication<Application>().filesDir}/tmp/.tiny.vnc")
                        }
                    }
                    _navigationEvents.tryEmit(GuiNavigationEvent.OpenAvnc(link, adaptToScreenSize, scaleRatio, useUnixSocket))
                }
                "x11" -> {
                    if (!Global.autoLaunchGui) continue
                    val args = feature["args"] as? List<String> ?: continue
                    val command = feature["command"] as? String ?: continue
                    viewModelScope.launch {
                        launchXServer(args)
                    }
                    if (!waitForFile("${getApplication<Application>().filesDir}/tmp/.X11-unix/X${extractDisplay(args)}")) {
                        continue
                    }
                    Global.sendCommand(command)
                    _navigationEvents.tryEmit(GuiNavigationEvent.OpenX11)
                }
            }
        }
    }

    private fun launchXServer(xserverArgs: List<String>) {
        xserverStarted = true
        val app = getApplication<Application>()
        val envKeys = arrayOf(
            "TMPDIR", "XKB_CONFIG_ROOT",
            "TERMUX_X11_DEBUG", "TERMUX_X11_OVERRIDE_PACKAGE"
        )
        val envVals = arrayOf(
            "${app.filesDir.absolutePath}/tmp",
            "${app.dataDir.absolutePath}/$code/usr/share/X11/xkb",
            "1",
            app.packageName
        )
        app.startService(Intent(app, CmdEntryPointService::class.java).apply {
            action = CmdEntryPointService.ACTION_START
            putExtra(CmdEntryPointService.EXTRA_ARGS, xserverArgs.toTypedArray())
            putExtra(CmdEntryPointService.EXTRA_ENV_KEYS, envKeys)
            putExtra(CmdEntryPointService.EXTRA_ENV_VALUES, envVals)
        })
    }

    private fun killXServer() {
        if (xserverStarted) {
            getApplication<Application>().startService(Intent(
                getApplication(), CmdEntryPointService::class.java
            ).apply { action = CmdEntryPointService.ACTION_STOP })
            xserverStarted = false
        }
    }

    override fun onCleared() {
        super.onCleared()
        Global.onSessionSignal9 = null // 防止回调泄漏
        killXServer()
    }

    private fun extractDisplay(args: List<String>): String {
        for (arg in args) {
            if (arg.startsWith(":")) return arg.drop(1)
        }
        return "0"
    }

    /**
     * 收集所有启用的 lstat-cache feature 的路径，解析通配符和变量，
     * 生成 --assured-path= 格式的 proot 参数列表。
     */
    @Suppress("UNCHECKED_CAST")
    private fun collectLstatCacheArgs(): List<String> {
        val features = config["feature"] as? List<Map<String, Any>> ?: return emptyList()
        val app = getApplication<Application>()
        val cacheDir = app.filesDir.absolutePath
        val containerDir = "${app.dataDir.absolutePath}/$code"

        val result = mutableListOf<String>()
        for (feature in features) {
            val type = feature["type"] as? String ?: continue
            if (type != "lstat-cache") continue
            if (feature["enabled"] as? Boolean != true) continue
            val paths = feature["path"] as? List<String> ?: continue

            for (rawPath in paths) {
                // 替换变量
                val resolved = rawPath
                    .replace("\$CACHE_DIR", cacheDir)
                    .replace("\$CONTAINER_DIR", containerDir)

                // 处理通配符
                val expanded = expandLstatPath(resolved)
                for (p in expanded) {
                    val escaped = p.replace(" ", "\\ ")
                    result.add("--assured-path=$escaped")
                }
            }
        }
        return result
    }

    private fun expandLstatPath(path: String): List<String> {
        val starIdx = path.indexOf('*')
        if (starIdx == -1) return listOf(path)

        // * 前后最近的两个 / 切出父目录和剩余路径
        val slashBeforeStar = path.lastIndexOf('/', starIdx)
        val slashAfterStar = path.indexOf('/', starIdx)

        val parentDir = if (slashBeforeStar >= 0) {
            path.substring(0, slashBeforeStar)
        } else {
            Log.w(TAG, "lstat-cache: * 前没有 /，无法定位父目录 : $path")
            return emptyList()
        }

        val suffix = if (slashAfterStar >= 0) path.substring(slashAfterStar) else ""

        val wildcardSegment = path.substring(slashBeforeStar + 1,
            if (slashAfterStar >= 0) slashAfterStar else path.length)

        val dir = File(parentDir)
        if (!dir.isDirectory) {
            Log.w(TAG, "lstat-cache: 父目录不存在 : $parentDir")
            return emptyList()
        }

        val pattern = globToRegex(wildcardSegment)
        return try {
            val files = dir.listFiles()
            if (files == null) {
                Log.w(TAG, "lstat-cache: 无法列出目录 : $parentDir")
                return emptyList()
            }
            val matched = files
                .filter { it.name != "." && it.name != ".." && pattern.matches(it.name) }
                .map { File(it.absolutePath + suffix) }
                .filter { candidate ->
                    val parent = candidate.parentFile ?: return@filter false
                    try {
                        parent.listFiles()?.any { it.name == candidate.name } ?: false
                    } catch (_: Exception) {
                        false
                    }
                }
                .map { it.absolutePath }
            if (matched.isNotEmpty()) {
                Log.i(TAG, "lstat-cache: $parentDir/*$suffix → ${matched.size} 个路径")
            } else {
                Log.w(TAG, "lstat-cache: 无匹配, $parentDir/*$suffix, ${files.size} 个候选")
            }
            matched
        } catch (e: SecurityException) {
            Log.w(TAG, "lstat-cache: 无权限 : $parentDir", e)
            emptyList()
        }
    }

    /**
     * 如果 storage feature 启用，检测已插入的外部存储设备，
     * 将 --tiny-storage 和初始 --bind= 参数注入 args 列表。
     */
    @Suppress("UNCHECKED_CAST")
    private fun collectStorageArgs(args: MutableList<String>) {
        val features = config["feature"] as? List<Map<String, Any>> ?: return
        val storageFeature = features.firstOrNull {
            (it["type"] as? String) == "storage" && it["enabled"] == true
        } ?: return

        // 通知 proot 启动 socket listener
        args.add("--tiny-storage")

        // 检测当前已挂载的外部存储，添加静态 bind
        val devices = TinyStorage.detectExternalStorage()
        for ((path, name) in devices) {
            args.add("--bind=$path:/mnt/$name")
        }
    }

    /** glob → regex，* 通配任意字符 */
    private fun globToRegex(glob: String): Regex {
        val parts = glob.split("*").map { Regex.escape(it) }
        return Regex("^${parts.joinToString(".*")}$")
    }

    @Suppress("UNCHECKED_CAST")
    private fun collectEnabledOptions(): MergedOptions {
        val rawOptions = config["options"] as? List<Map<String, Any>> ?: emptyList()
        return collectOptionsRecursive(rawOptions)
    }

    @Suppress("UNCHECKED_CAST")
    private fun collectOptionsRecursive(options: List<Map<String, Any>>): MergedOptions {
        val result = MergedOptions()
        for (option in options) {
            val type = option["type"] as? String ?: continue
            if (type == "options") {
                val subs = option["options"] as? List<Map<String, Any>> ?: emptyList()
                result += collectOptionsRecursive(subs)
            } else if (type == "option") {
                if (option["enabled"] as? Boolean == true) {
                    result += option
                }
            }
        }
        return result
    }

    private data class MergedOptions(
        val env: MutableList<String> = mutableListOf(),
        val path: MutableList<String> = mutableListOf(),
        val ldLibraryPath: MutableList<String> = mutableListOf(),
        val ldPreload: MutableList<String> = mutableListOf(),
        val args: MutableList<String> = mutableListOf(),
        val preStartHostCommands: MutableList<String> = mutableListOf(),
        val postStartContainerCommands: MutableList<String> = mutableListOf(),
        val postEndHostCommands: MutableList<String> = mutableListOf()
    ) {
        @Suppress("UNCHECKED_CAST")
        operator fun plusAssign(option: Map<String, Any>) {
            (option["env"] as? List<String>)?.let { env.addAll(it) }
            (option["path"] as? List<String>)?.let { path.addAll(it) }
            (option["ld_library_path"] as? List<String>)?.let { ldLibraryPath.addAll(it) }
            (option["ld_preload"] as? List<String>)?.let { ldPreload.addAll(it) }
            (option["args"] as? List<String>)?.let { args.addAll(it) }
            (option["pre_start_host_command"] as? String)?.let { preStartHostCommands.add(it) }
            (option["post_start_container_command"] as? String)?.let { postStartContainerCommands.add(it) }
            (option["post_end_host_command"] as? String)?.let { postEndHostCommands.add(it) }
        }

        operator fun plusAssign(other: MergedOptions) {
            env.addAll(other.env)
            path.addAll(other.path)
            ldLibraryPath.addAll(other.ldLibraryPath)
            ldPreload.addAll(other.ldPreload)
            args.addAll(other.args)
            preStartHostCommands.addAll(other.preStartHostCommands)
            postStartContainerCommands.addAll(other.postStartContainerCommands)
            postEndHostCommands.addAll(other.postEndHostCommands)
        }
    }

    private fun extractPort(link: String): Int? {
        val portRegex = Regex(":(\\d+)(?:/|$)")
        return portRegex.find(link)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** 读取内置实验性功能开关状态（持久化在 config["experimental"] 下） */
    private fun isExperimentalFeatureEnabled(key: String): Boolean {
        @Suppress("UNCHECKED_CAST")
        val experimental = config["experimental"] as? Map<String, Any> ?: return false
        return experimental[key] as? Boolean == true
    }

    /**
     * 构建容器启动后在容器内拉起 systema 的命令。
     *
     * systema（https://github.com/system-alphabet/systema）是一个非 pid1 的
     * systemd 兼容层，通过 D-Bus 提供 org.freedesktop.systemd1 接口，
     * 使 systemctl 等 systemd 前端工具在无法运行真正 systemd 的环境
     * （如 proot 容器）中继续工作。
     *
     * 行为（均为尽力而为，不阻断容器启动）：
     *  1. 依次在 PATH、/usr/local/bin、/usr/bin 中查找 systema-sysi 与
     *     systema-sysw.systemd；未安装时仅打印提示，不改动容器系统状态
     *     （避免影响正常启动流程）；
     *  2. 找到则先创建 /run/systemd/system——systemd 257+ 的 systemctl
     *     只有在该目录存在时才认为系统已启动（sd_booted），否则即便
     *     D-Bus 总线可用也会直接拒绝执行；
     *  3. 确保 machine-id 存在（dbus-daemon --system 缺它无法启动，
     *     同时同步 /etc/machine-id 供 systemd 工具读取）；
     *  4. 若系统总线未运行且容器内有 dbus-daemon，则拉起系统总线，
     *     并等待总线套接字就绪（最多约 3 秒）再启动 systema，
     *     避免 systema 抢在总线之前启动而无法注册服务；
     *  5. 部署 D-Bus 策略 drop-in（/etc/dbus-1/system.d/99-systema-tiny.conf）
     *     并 SIGHUP 重载 dbus-daemon：Debian 原版
     *     org.freedesktop.systemd1.conf 只允许 user="root" 认领
     *     org.freedesktop.systemd1，而 proot 下所有进程的内核 uid 都是
     *     安卓应用的 uid（假 root 只骗过文件权限检查，SO_PEERCRED 照实
     *     相报），systema-sysw 的 RequestName 会被策略拒绝（AccessDenied），
     *     systemd1 始终无人认领，systemctl 就会走 D-Bus activation 并在
     *     proot 下因 setuid 助手失效而报
     *     "The permission of the setuid helper is not correct"。
     *     drop-in 以 context="default" 放行该名字的 own/send/receive，
     *     SIGHUP 让 dbus-daemon 重读策略（man dbus-daemon：策略变更
     *     随 SIGHUP 生效）；每次启动幂等重写，卸载 systema 不会回滚，
     *     属实验性功能已知权衡；
     *  6. 后台启动 systema-sysi（日志写入 /var/log/systema.log）——它会
     *     拉起控制面 systema-sysa 并创建 /run/systema/control.socket；
     *  7. 等待 control.socket 就绪（最多约 20 秒，sysa 需串行拉起多个
     *     worker），再显式启动 systema-sysw.systemd（在总线上认领
     *     org.freedesktop.systemd1 并响应 systemctl 的 D-Bus 桥接进程）。
     *     实测 sysi 只会按需拉起 worker（且开机时可能因 notify 竞态停住），
     *     不显式启动它 systemctl 就会因 systemd1 无人认领而走 D-Bus
     *     activation，在 proot 下必然失败（setuid 助手不可用）。
     *     sysw 自带重连逻辑，若 sysa 尚未就绪会自动重试。
     */
    private fun buildSystemaStartCommand(): String = listOf(
        "sa=\$(command -v systema-sysi 2>/dev/null || true)",
        "[ -z \"\$sa\" ] && [ -x /usr/local/bin/systema-sysi ] && sa=/usr/local/bin/systema-sysi",
        "[ -z \"\$sa\" ] && [ -x /usr/bin/systema-sysi ] && sa=/usr/bin/systema-sysi",
        "sw=\$(command -v systema-sysw.systemd 2>/dev/null || true)",
        "[ -z \"\$sw\" ] && [ -x /usr/local/bin/systema-sysw.systemd ] && sw=/usr/local/bin/systema-sysw.systemd",
        "[ -z \"\$sw\" ] && [ -x /usr/bin/systema-sysw.systemd ] && sw=/usr/bin/systema-sysw.systemd",
        "if [ -n \"\$sa\" ]; then " +
            "mkdir -p /run/systemd/system /run/dbus /run/systema /var/log/systema /etc/dbus-1/system.d; " +
            "[ -s /etc/machine-id ] || { dbus-uuidgen --ensure >/dev/null 2>&1; " +
            "[ -s /var/lib/dbus/machine-id ] && cat /var/lib/dbus/machine-id >/etc/machine-id; } 2>/dev/null || true; " +
            "if command -v dbus-daemon >/dev/null 2>&1 && [ ! -S /run/dbus/system_bus_socket ]; then " +
            "(dbus-daemon --system --fork >/dev/null 2>&1 || true); fi; " +
            "i=0; while [ ! -S /run/dbus/system_bus_socket ] && [ \$i -lt 10 ]; do sleep 0.3; i=\$((i+1)); done; " +
            "if [ -S /run/dbus/system_bus_socket ]; then " +
            "printf '%s\\n' " +
            "'<busconfig>' " +
            "'  <policy context=\"default\">' " +
            "'    <allow own=\"org.freedesktop.systemd1\"/>' " +
            "'    <allow send_destination=\"org.freedesktop.systemd1\"/>' " +
            "'    <allow receive_sender=\"org.freedesktop.systemd1\"/>' " +
            "'  </policy>' " +
            "'</busconfig>' >/etc/dbus-1/system.d/99-systema-tiny.conf; " +
            "dpid=\$(cat /run/dbus/pid 2>/dev/null); " +
            "[ -n \"\$dpid\" ] && kill -HUP \"\$dpid\" 2>/dev/null || " +
            "pkill -HUP -x dbus-daemon 2>/dev/null || true; " +
            "else echo \"[tiny] warning: system bus unavailable, systema may not work\"; fi; " +
            "nohup \"\$sa\" >/var/log/systema.log 2>&1 & " +
            "echo \"[tiny] systema started: \$sa\"; " +
            "if [ -n \"\$sw\" ]; then " +
            "j=0; while [ ! -S /run/systema/control.socket ] && [ \$j -lt 40 ]; do sleep 0.5; j=\$((j+1)); done; " +
            "[ -S /run/systema/control.socket ] || echo \"[tiny] warning: systema control socket not ready yet\"; " +
            "nohup \"\$sw\" >>/var/log/systema.log 2>&1 & " +
            "echo \"[tiny] systema systemd1 bridge started: \$sw\"; " +
            "else echo \"[tiny] warning: systema-sysw.systemd not found, systemctl will not work\"; fi; " +
            "else echo \"[tiny] systema-sysi not found; install systema first (experimental feature)\"; fi"
    ).joinToString("; ")

    /**
     * 将 VNC 服务端启动命令适配为「TCP 端口 + Unix 套接字」双监听模式。
     *
     * 镜像自带的示例命令（如 Xtigervnc）通常写作
     * "-rfbport -1 -rfbunixpath /tmp/.tiny.vnc"，即仅监听 Unix 套接字；
     * 此时「从 Unix 套接字接收 VNC」开关关闭后，App 侧等待并连接的是
     * link 中声明的 TCP 端口（如 vnc://127.0.0.1:5906），服务端却不会
     * 在该端口上监听，开关形同虚设。
     *
     * 这里在发送前把 -rfbport 的值（含 -1）替换为 link 中的端口；
     * 注意必须保留 -rfbunixpath：镜像命令在启动桌面（startxfce4）前
     * 会循环等待套接字文件出现，若移除该参数，套接字永远不会创建，
     * 桌面永远不会启动，客户端连上后只能看到黑屏的根窗口。
     * TigerVNC 支持同时监听 Unix 套接字与 TCP 端口（vncExtInit.cc 中
     * 两类监听器依次创建），因此保留套接字参数即可两全其美：
     * 容器内部流程照常，外部客户端也能通过 TCP 连接。
     * 对不含 rfb 参数的命令（如 tmoe 的 startvnc）原样返回。
     * 仅在运行时生效，不修改保存在配置中的命令原文。
     *
     * @return 适配后的命令，以及适配后命令是否仍会创建 Unix 套接字文件
     *         （用于判断 TCP 端口就绪后是否还需要等待套接字以确认桌面就绪）
     */
    private fun adaptVncCommandForTcp(command: String, port: Int?): Pair<String, Boolean> {
        if (port == null) return command to command.contains("-rfbunixpath")
        val adapted = command.replace(Regex("""-rfbport[ =]-?\d+\b"""), "-rfbport $port")
        return adapted to adapted.contains(Regex("""-rfbunixpath[ =]\S+"""))
    }

    private suspend fun waitForPort(port: Int, timeoutMs: Long = 15_000): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (checkTcpPort(port) || checkUdpPort(port)) {
                    return@withTimeoutOrNull true
                }
                delay(500)
            }
            return@withTimeoutOrNull false
        } ?: false
    }

    private fun checkTcpPort(port: Int): Boolean {
        return try {
            ServerSocket(port).close()
            false
        } catch (e: BindException) {
            true
        }
    }

    private fun checkUdpPort(port: Int): Boolean {
        return try {
            DatagramSocket(port).close()
            false
        } catch (e: BindException) {
            true
        }
    }

    private suspend fun waitForFile(filePath: String, timeoutMs: Long = 15_000): Boolean {
        val file = File(filePath)
        var timer = 0
        while (timeoutMs > timer) {
            if (file.exists()) return true
            delay(500)
            timer += 500
        }
        return false
    }


    fun saveConfig() {
        ConfigManager.save(code, config)
    }

    class Factory(private val application: Application, private val code: String) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ContainerMainViewModel(application, code) as T
        }
    }
}
