package com.nanming.pkb

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private companion object {
        /** 开源仓库地址（与 UpdateChecker 检查的仓库一致） */
        const val REPO_URL = "https://github.com/NanMingMeng/phone-keyboard-bridge"
    }

    private lateinit var prefs: Prefs
    private lateinit var webView: WebView
    private lateinit var setupScroll: ScrollView
    private lateinit var addressInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var qrBtn: Button
    private lateinit var resumeBtn: Button
    private lateinit var scanBtn: Button
    private lateinit var changeBtn: Button
    private lateinit var statusText: TextView
    private lateinit var foundList: TextView
    private lateinit var helpToggle: Button
    private lateinit var helpBox: View
    private lateinit var manualToggle: Button
    private lateinit var manualBox: View

    // 检查更新（原来在「功能合集」页，现移到主页）
    private val updateHandler = Handler(Looper.getMainLooper())
    private val updateWorker = Executors.newSingleThreadExecutor()
    private var updateChecking = false
    /**
     * 注入到网页里的增强脚本，正文在 assets/inject.js（改脚本不用再动 Kotlin）。
     *   1. 图片和文件可同时挂入附件队列（chip 显示清单，可单个移除）；
     *   2. 发送前可核对：点图片 → 页面内放大预览；点文件 → 系统应用打开；
     *   3. 点「粘贴到电脑」逐个发出附件并回报成功/失败，之后若输入框有文字也一并发出；
     *   4. 修复电脑端 setBusy 漏掉文件按钮；input 支持 multiple。
     */
    private var autoSendJsCache: String? = null

    private fun autoSendJs(): String {
        autoSendJsCache?.let { return it }
        val text = try {
            assets.open("inject.js").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            android.util.Log.e("PKB-INJECT", "读取 inject.js 失败: " + e.message)
            ""
        }
        autoSendJsCache = text
        return text
    }

    /** 网页 input type=file 的回调，同一时刻只能挂一个 */
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val scanPool = Executors.newFixedThreadPool(40)
    private val connectPool = Executors.newSingleThreadExecutor()

    /** 上次已经为哪个 url 找过地址，避免连不上时反复扫描 */
    private var recoveringFor = ""

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val text = result.data?.getStringExtra(QrScanActivity.EXTRA_TEXT)?.trim().orEmpty()
            handleScanned(text)
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        PollService.start(this)
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
        } else {
            statusText.text = getString(R.string.qr_need_camera)
        }
    }

    /** 网页选图片 / 选文件的结果回调 */
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb != null) {
            cb.onReceiveValue(chooserUris(result.resultCode, result.data))
        }
    }

    /**
     * 最近一次选择到的真实 content:// URI，按显示文件名索引。
     * 预览文件时优先用它直接交给系统应用打开，不必把整个文件读成 base64 再过桥，
     * 大文件（几十上百 MB）也就不会再卡死或 OOM。
     */
    private val pickedUris = java.util.LinkedHashMap<String, Uri>()

    private fun chooserUris(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != RESULT_OK || data == null) {
            return null
        }
        val clip = data.clipData
        val uris: Array<Uri>? = if (clip != null && clip.itemCount > 0) {
            Array(clip.itemCount) { clip.getItemAt(it).uri }
        } else {
            data.data?.let { arrayOf(it) }
        }
        uris?.forEach { rememberPickedUri(it) }
        return uris
    }

    /** 记住一次选择的 URI，并取出它的显示文件名作为索引 */
    private fun rememberPickedUri(uri: Uri) {
        try {
            var name: String? = null
            contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) { name = cursor.getString(idx) }
                }
            }
            val key = name ?: uri.lastPathSegment ?: return
            pickedUris[key] = uri
        } catch (e: Exception) {
        }
    }

    /** 供 JS 桥查询：按文件名找当初选择时的真实 URI */
    fun findPickedUri(name: String): Uri? = pickedUris[name]

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        migrateComputers()

        webView = findViewById(R.id.webView)
        setupScroll = findViewById(R.id.setupScroll)
        addressInput = findViewById(R.id.addressInput)
        connectBtn = findViewById(R.id.connectBtn)
        qrBtn = findViewById(R.id.qrBtn)

        findViewById<View>(R.id.updateBtn).setOnClickListener {
            checkUpdate()
        }

        // 开源信息：点地址复制，点按钮打开仓库
        findViewById<TextView>(R.id.repoUrl).setOnClickListener { copyRepoUrl() }
        findViewById<View>(R.id.starBtn).setOnClickListener { openRepoPage() }
        resumeBtn = findViewById(R.id.resumeBtn)
        scanBtn = findViewById(R.id.scanBtn)
        changeBtn = findViewById(R.id.changeBtn)
        statusText = findViewById(R.id.setupStatus)
        foundList = findViewById(R.id.foundList)
        helpToggle = findViewById(R.id.helpToggle)
        helpBox = findViewById(R.id.helpBox)
        manualToggle = findViewById(R.id.manualToggle)
        manualBox = findViewById(R.id.manualBox)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mediaPlaybackRequiresUserGesture = false
            // 内置页面版：页面从 assets 加载，需要允许 file:// 页面读文件并发跨域请求
            allowFileAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
        }
        // 网页里的「选图片/拍照」和「发送文件」用的是 input type=file，
        // Android WebView 默认不处理它，App 不实现 onShowFileChooser 就会点击无反应。

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                // 上一次没消费掉的回调必须先作废，否则会泄漏
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    callback?.onReceiveValue(null)
                    false
                }
            }

            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                android.util.Log.i("PKB-CONSOLE", (msg?.message() ?: "") + " @" + (msg?.lineNumber() ?: 0))
                return true
            }
        }

        webView.addJavascriptInterface(PreviewBridge(this), "PkbPreview")
        webView.addJavascriptInterface(ComputerBridge(this), "PkbComputers")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && !url.startsWith("about:")) {
                    prefs.lastOk = true
                    statusText.text = ""
                }
                syncDeviceId(view)
                // 注入后回读一次，确认脚本执行成功且按钮已插入（便于排查）
                view?.evaluateJavascript(
                    "(function(){['notifyBtn','enableNotifyBtn','guide'].forEach(function(id){" +
                        "var e=document.getElementById(id); if(e){e.style.display='none';}});" +
                        "var g=document.getElementById('guideClose'); if(g){g.click();}" +
                        "})();", null
                )
                view?.evaluateJavascript(
                    autoSendJs() + "\n;(function(){return 'attach=' + (window.__pkbAttach ? 1 : 0);})();"
                ) { result ->
                    android.util.Log.i("PKB-INJECT", "result=" + result)
                }
            }

            /**
             * 导航拦截：内置页面只应停留在 assets 里。
             * 页面里若出现外链（或被打到别的站点），一律交系统浏览器打开，
             * 避免打字界面被导航走、也避免 JS 桥暴露给外部页面。
             */
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val target = request?.url ?: return false
                val url = target.toString()

                // assets 内部资源与页面内锚点：允许留在 WebView
                if (url.startsWith("file:///android_asset/")) { return false }
                if (url.startsWith("about:") || url.startsWith("javascript:")) { return false }
                if (url.startsWith("data:")) { return false }
                if (url.startsWith("blob:")) { return false }

                // 与当前连接同一台电脑的请求（页面自身的接口调用）留在 WebView
                val saved = prefs.url
                if (saved.isNotEmpty()) {
                    val savedHost = Uri.parse(saved).host
                    if (!savedHost.isNullOrEmpty() && target.host == savedHost) { return false }
                }

                // 其余一律外部打开
                openExternal(url)
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val detail = error?.description?.toString().orEmpty()
                    failBackToSetup(
                        if (detail.isEmpty()) getString(R.string.err_open_failed)
                        else getString(R.string.err_open_failed_detail, detail)
                    )
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) {
                    failBackToSetup(getString(R.string.err_http, errorResponse?.statusCode ?: -1))
                }
            }
        }

        connectBtn.setOnClickListener { connectWithInput() }
        qrBtn.setOnClickListener { startQrScan() }
        resumeBtn.setOnClickListener {
            val saved = prefs.url
            if (saved.isNotEmpty()) {
                openUrl(saved)
            } else {
                statusText.text = getString(R.string.hint_no_saved)
            }
        }
        scanBtn.setOnClickListener { scanLan() }
        changeBtn.setOnClickListener { showSetup() }
        helpToggle.setOnClickListener {
            if (helpBox.visibility == View.VISIBLE) {
                helpBox.visibility = View.GONE
                helpToggle.text = getString(R.string.setup_help_toggle)
            } else {
                helpBox.visibility = View.VISIBLE
                helpToggle.text = getString(R.string.setup_help_hide)
            }
        }

        manualToggle.setOnClickListener {
            if (manualBox.visibility == View.VISIBLE) {
                manualBox.visibility = View.GONE
                manualToggle.text = getString(R.string.setup_manual_toggle)
            } else {
                manualBox.visibility = View.VISIBLE
                manualToggle.text = getString(R.string.setup_manual_hide)
            }
        }

        resumeBtn.visibility = if (prefs.url.isEmpty()) View.GONE else View.VISIBLE
        renderComputers()

        // 第一次用（还没有地址）就把连接条件摊开，先让人看一遍
        if (prefs.url.isEmpty()) {
            helpBox.visibility = View.VISIBLE
            helpToggle.text = getString(R.string.setup_help_hide)
        }

        PermissionGuide.maybeGuide(this)

        if (prefs.url.isEmpty()) {
            showSetup()
        } else {
            addressInput.setText(prefs.url)
            if (prefs.lastOk) {
                openUrl(prefs.url)
            } else {
                showSetup()
                statusText.text = getString(R.string.hint_last_failed, prefs.baseUrl)
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra("from_call", false) == true) {
            enterTypingPage()
        }
    }

    /** 电脑点「打开打字界面」时调用：确保真的切到打字页，而不是只 reload 一个隐藏的 WebView */
    private fun enterTypingPage() {
        if (prefs.url.isEmpty()) {
            showSetup()
            statusText.text = getString(R.string.hint_called_not_connected)
            return
        }
        if (webView.visibility != View.VISIBLE) {
            addressInput.setText(prefs.url)
            openUrl(prefs.url)
        } else {
            webView.reload()
        }
    }

    @Deprecated("兼容旧版返回键行为")
    override fun onBackPressed() {
        // 打字页按返回 = 回连接页（可以扫码/换电脑）。
        // 连接不丢：连接页有「继续上次的连接」，一下就能回到打字页。
        if (webView.visibility == View.VISIBLE) {
            if (webView.canGoBack()) {
                webView.goBack()
            } else {
                showSetup()
                statusText.text = getString(R.string.hint_back_to_setup)
            }
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        updateHandler.removeCallbacksAndMessages(null)
        updateWorker.shutdownNow()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        PermissionGuide.onResume(this)
    }

    // ---------- 开源信息 ----------

    private fun copyRepoUrl() {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("PKB repo", REPO_URL))
        Toast.makeText(this, getString(R.string.about_url_copied), Toast.LENGTH_SHORT).show()
    }

    private fun openRepoPage() {
        Toast.makeText(this, getString(R.string.about_star_toast), Toast.LENGTH_SHORT).show()
        openExternal(REPO_URL)
    }

    // ---------- 检查更新（原「功能合集」页，现放主页） ----------

    private fun checkUpdate() {
        if (updateChecking) {
            return
        }
        updateChecking = true
        statusText.text = getString(R.string.tools_checking)

        updateWorker.execute {
            var result: UpdateChecker.Result? = null
            var error: String? = null
            try {
                result = UpdateChecker.check(this)
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            val r = result
            val err = error
            updateHandler.post {
                updateChecking = false
                statusText.text = ""
                if (r == null) {
                    val msg = String.format(getString(R.string.tools_check_failed), err ?: "")
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                } else {
                    showUpdateResult(r)
                }
            }
        }
    }

    private fun showUpdateResult(r: UpdateChecker.Result) {
        if (r.hasUpdate) {
            val message = StringBuilder()
            message.append(
                String.format(
                    getString(R.string.tools_dialog_current),
                    r.currentVersion, r.latestVersion
                )
            )
            if (r.releaseTag.isNotBlank()) {
                message.append("\n")
                message.append(String.format(getString(R.string.tools_dialog_tag), r.releaseTag))
            }
            if (r.notes.isNotBlank()) {
                message.append("\n\n")
                message.append(r.notes.take(600))
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.tools_update_title)
                .setMessage(message.toString())
                .setPositiveButton(R.string.tools_open_page) { _, _ ->
                    openExternal(if (r.apkUrl.isNotBlank()) r.apkUrl else r.pageUrl)
                }
                .setNegativeButton(R.string.tools_later, null)
                .show()
        } else {
            Toast.makeText(this, getString(R.string.tools_latest_toast), Toast.LENGTH_SHORT).show()
        }
    }

    private fun openExternal(url: String) {
        if (url.isBlank()) {
            Toast.makeText(this, getString(R.string.tools_no_link), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.tools_no_link), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSetup() {
        renderComputers()
        setupScroll.visibility = View.VISIBLE
        webView.visibility = View.GONE
        changeBtn.visibility = View.GONE
    }

    private fun showWeb() {
        setupScroll.visibility = View.GONE
        webView.visibility = View.VISIBLE
        changeBtn.visibility = View.VISIBLE
    }

    /** 加载失败统一兜底：回到连接页并给一句人话，绝不把人丢在白屏里。 */
    private fun failBackToSetup(reason: String) {
        prefs.lastOk = false
        showSetup()
        addressInput.setText(prefs.url)
        manualBox.visibility = View.VISIBLE
        manualToggle.text = getString(R.string.setup_manual_hide)
        resumeBtn.visibility = if (prefs.url.isEmpty()) View.GONE else View.VISIBLE
        statusText.text = getString(R.string.hint_fail_back, reason)
    }

    private fun startQrScan() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun handleScanned(raw: String) {
        if (raw.isEmpty()) return
        val parsed = parseAddress(raw)
        if (parsed == null) {
            addressInput.setText(raw)
            statusText.text = getString(R.string.qr_invalid)
            return
        }
        addressInput.setText(parsed.third)
        statusText.text = ""
        Toast.makeText(this, getString(R.string.toast_scanned, parsed.first), Toast.LENGTH_SHORT).show()
        connectTo(parsed.first, parsed.second, parsed.third)
    }

    private fun connectWithInput() {
        val parsed = parseAddress(addressInput.text.toString())
        if (parsed == null) {
            statusText.text = getString(R.string.err_bad_address)
            return
        }
        connectTo(parsed.first, parsed.second, parsed.third)
    }

    private fun connectTo(base: String, token: String, full: String) {
        val c = upsertComputer(base, token, full)
        activateComputer(c)
        renderComputers()
        openUrl(c.url)
    }

    /** 先探一下端口能不能连上，再切到网页；连不上就尝试按 token 找回电脑的新地址。 */
    private fun openUrl(url: String) {
        val uri = Uri.parse(url)
        val host = uri.host
        if (host.isNullOrEmpty()) {
            failBackToSetup(getString(R.string.err_no_host))
            return
        }
        val port = if (uri.port > 0) uri.port else 3004
        statusText.text = getString(R.string.hint_connecting, host, port)
        connectPool.execute {
            val reachable = try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 1500)
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (reachable) {
                runOnUiThread {
                    recoveringFor = ""
                    statusText.text = ""
                    showWeb()
                    // 页面改用 App 内置 assets，电脑地址通过 u 参数传入；
                    // n=电脑名（页面显示）、c=电脑id（草稿与快捷语句按电脑分开）
                    val active = prefs.computers().firstOrNull { it.id == prefs.activeComputerId }
                    val cname = Uri.encode(active?.name ?: "")
                    val cid = Uri.encode(active?.id ?: "")
                    webView.loadUrl("file:///android_asset/index.html?u=" + url
                        + "&n=" + cname + "&c=" + cid)
                    PollService.start(this)
                }
                return@execute
            }

            // 连不上：可能手机热点重开后电脑换了 IP。
            // 扫局域网，对端口通的每台 POST /heartbeat（带 X-Token），200 的就是认这个 token 的电脑。
            val token = prefs.token
            if (token.isNotEmpty() && recoveringFor != url) {
                recoveringFor = url
                val prefixes = candidatePrefixes(host)
                if (prefixes.isNotEmpty()) {
                    runOnUiThread { statusText.text = getString(R.string.recover_scanning, host, port) }
                    val newHost = findHostByToken(prefixes, token, port)
                    if (newHost != null && newHost != host) {
                        updateComputerAddress(token, newHost, port)
                        runOnUiThread {
                            statusText.text = getString(R.string.recover_found, newHost, port)
                            openUrl("http://$newHost:$port/?t=$token")
                        }
                        return@execute
                    }
                }
            }

            runOnUiThread {
                prefs.lastOk = false
                showSetup()
                addressInput.setText(url)
                manualBox.visibility = View.VISIBLE
                manualToggle.text = getString(R.string.setup_manual_hide)
                statusText.text = getString(R.string.err_unreachable, host, port)
            }
        }
    }

    private fun parseAddress(raw: String): Triple<String, String, String>? {
        var text = raw.trim()
        if (text.isEmpty()) return null
        if (!text.startsWith("http://") && !text.startsWith("https://")) {
            text = "http://$text"
        }
        val uri = Uri.parse(text)
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 3004
        val token = uri.getQueryParameter("t")
        if (token.isNullOrEmpty()) return null
        val base = "http://$host:$port"
        return Triple(base, token, "$base/?t=$token")
    }

    private fun syncDeviceId(view: WebView?) {
        if (view == null) return
        val id = prefs.deviceId
        view.evaluateJavascript("localStorage.getItem('pkb-device-id')") { value ->
            val pageId = value?.trim('"')
            if (pageId != id) {
                view.evaluateJavascript("localStorage.setItem('pkb-device-id', '$id');", null)
                view.reload()
            }
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001
                )
            }
        }
    }

    /** 本机所在的私网 /24 网段（可能有多个：热点 ap、已连 Wi-Fi），外加失效地址所在网段 */
    private fun candidatePrefixes(failedHost: String?): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val a = addr.address
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val ip = a.hostAddress ?: continue
                        val plen = addr.networkPrefixLength.toInt()
                        // 排除 /30、/31、/32 这种点对点或隧道地址，它们扫 /24 没有意义
                        if (plen in 8..28 &&
                            (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172."))
                        ) {
                            val parts = ip.split(".")
                            if (parts.size == 4) out.add("${parts[0]}.${parts[1]}.${parts[2]}")
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (!failedHost.isNullOrEmpty()) {
            val parts = failedHost.split(".")
            if (parts.size == 4) out.add("${parts[0]}.${parts[1]}.${parts[2]}")
        }
        return out.toList()
    }

    /** 找“认这个 token”的电脑：端口通了就用 /heartbeat 试 token，200 即命中 */
    private fun findHostByToken(prefixes: List<String>, token: String, port: Int): String? {
        val found = java.util.concurrent.atomic.AtomicReference<String>(null)
        val latch = java.util.concurrent.CountDownLatch(1)
        val remaining = AtomicInteger(0)
        for (p in prefixes) for (i in 1..254) remaining.incrementAndGet()
        for (p in prefixes) {
            for (i in 1..254) {
                val host = "$p.$i"
                scanPool.execute {
                    try {
                        if (found.get() == null) {
                            Socket().use { socket ->
                                socket.connect(InetSocketAddress(host, port), 450)
                                if (found.get() == null && probeToken(host, port, token)) {
                                    found.compareAndSet(null, host)
                                    latch.countDown()
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        if (remaining.decrementAndGet() == 0) latch.countDown()
                    }
                }
            }
        }
        try {
            latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
        return found.get()
    }

    /** 用 token 问一台电脑的 /heartbeat：200 = token 对得上（403 = 不是这台） */
    private fun probeToken(host: String, port: Int, token: String): Boolean {
        var conn: java.net.HttpURLConnection? = null
        return try {
            val u = java.net.URL("http://$host:$port/heartbeat")
            conn = (u.openConnection() as java.net.HttpURLConnection)
            conn.requestMethod = "POST"
            conn.connectTimeout = 1200
            conn.readTimeout = 1200
            conn.doOutput = true
            conn.setRequestProperty("X-Token", token)
            conn.setRequestProperty("X-Device-Id", prefs.deviceId)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write("{}".toByteArray()) }
            conn.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 把 token 对应的那台电脑记录的地址改成新 IP（当前电脑同步更新 url/base） */
    private fun updateComputerAddress(token: String, host: String, port: Int) {
        val base = "http://$host:$port"
        val full = "$base/?t=$token"
        val list = prefs.computers()
        val c = list.firstOrNull { it.token == token } ?: return
        if (c.baseUrl == base) return
        c.baseUrl = base
        c.url = full
        prefs.saveComputers(list)
        if (prefs.activeComputerId == c.id) {
            prefs.baseUrl = base
            prefs.url = full
        }
        runOnUiThread { renderComputers() }
    }

    private fun scanLan() {
        val prefixes = candidatePrefixes("")
        if (prefixes.isEmpty()) {
            statusText.text = getString(R.string.err_no_wifi)
            return
        }
        statusText.text = getString(R.string.hint_scanning, prefixes.joinToString(" / "))
        scanBtn.isEnabled = false
        foundList.text = ""
        val found = java.util.Collections.synchronizedList(mutableListOf<String>())
        val remaining = AtomicInteger(prefixes.size * 254)
        for (p in prefixes) {
            for (i in 1..254) {
                val host = "$p.$i"
                scanPool.execute {
                    try {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(host, 3004), 500)
                            found.add(host)
                        }
                    } catch (_: Exception) {
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            val snapshot = synchronized(found) { found.toList() }
                            runOnUiThread { onScanDone(snapshot) }
                        }
                    }
                }
            }
        }
    }

    private fun onScanDone(hosts: List<String>) {
        scanBtn.isEnabled = true
        if (hosts.isEmpty()) {
            statusText.text = getString(R.string.err_scan_none)
            return
        }
        val token = prefs.token
        foundList.text = hosts.joinToString("\n")
        if (token.isNotEmpty()) {
            val target = "http://${hosts.first()}:3004/?t=$token"
            addressInput.setText(target)
            statusText.text = getString(R.string.hint_scan_found_auto, hosts.size)
        } else {
            statusText.text = getString(R.string.hint_scan_found_manual, hosts.size)
        }
    }

    // ---------- 多台电脑：记住、切换、改名、删除 ----------

    /** 老版本只存了一台电脑，升级后把它搬进列表 */
    private fun migrateComputers() {
        if (prefs.computers().isNotEmpty()) return
        val url = prefs.url
        if (url.isEmpty() || prefs.token.isEmpty()) return
        val c = Computer(
            id = "pc-" + UUID.randomUUID().toString().take(8),
            name = "电脑 1",
            url = url,
            baseUrl = prefs.baseUrl,
            token = prefs.token
        )
        prefs.saveComputers(listOf(c))
        prefs.activeComputerId = c.id
    }

    /** 新增或更新一台电脑：同一令牌视为同一台（换 IP 时自动更新地址，不重复添加） */
    private fun upsertComputer(base: String, token: String, full: String): Computer {
        val list = prefs.computers()
        val existing = list.firstOrNull { it.token == token }
        if (existing != null) {
            existing.url = full
            existing.baseUrl = base
            prefs.saveComputers(list)
            return existing
        }
        val used = list.map { it.name }.toSet()
        var n = list.size + 1
        var name = "电脑 $n"
        while (name in used) {
            n++
            name = "电脑 $n"
        }
        val c = Computer(
            id = "pc-" + UUID.randomUUID().toString().take(8),
            name = name,
            url = full,
            baseUrl = base,
            token = token
        )
        list.add(c)
        prefs.saveComputers(list)
        return c
    }

    /** 把某台电脑设为当前活动电脑（url/base/token 三件套跟着切过去） */
    private fun activateComputer(c: Computer) {
        prefs.activeComputerId = c.id
        prefs.url = c.url
        prefs.baseUrl = c.baseUrl
        prefs.token = c.token
    }

    private fun switchToComputer(c: Computer) {
        activateComputer(c)
        statusText.text = ""
        renderComputers()
        openUrl(c.url)
    }

    /** 画出连接页的「我的电脑」列表 */
    private fun renderComputers() {
        val box = findViewById<View>(R.id.computersBox) ?: return
        val list = findViewById<LinearLayout>(R.id.computersList) ?: return
        val items = prefs.computers()
        list.removeAllViews()
        if (items.isEmpty()) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        val activeId = prefs.activeComputerId
        items.forEach { c ->
            val row = layoutInflater.inflate(R.layout.item_computer, list, false)
            row.findViewById<TextView>(R.id.computerName).text = c.name
            row.findViewById<TextView>(R.id.computerHost).text =
                c.baseUrl.removePrefix("http://").removePrefix("https://")
            val badge = row.findViewById<TextView>(R.id.computerBadge)
            if (c.id == activeId) {
                badge.visibility = View.VISIBLE
                badge.text = getString(R.string.computer_current)
            } else {
                badge.visibility = View.GONE
            }
            row.setOnClickListener {
                switchToComputer(c)
            }
            row.setOnLongClickListener {
                showComputerMenu(c)
                true
            }
            list.addView(row)
        }
    }

    private fun showComputerMenu(c: Computer) {
        val options = arrayOf(
            getString(R.string.computer_menu_connect),
            getString(R.string.computer_menu_rename),
            getString(R.string.computer_menu_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(c.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> switchToComputer(c)
                    1 -> renameComputer(c)
                    2 -> deleteComputer(c)
                }
            }
            .show()
    }

    private fun renameComputer(c: Computer) {
        val input = EditText(this)
        input.setText(c.name)
        input.setSelection(c.name.length)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val wrap = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.computer_rename_title)
            .setView(wrap)
            .setPositiveButton(R.string.computer_save) { _, _ ->
                val nn = input.text.toString().trim()
                val list = prefs.computers()
                list.firstOrNull { it.id == c.id }?.name = nn.ifEmpty { c.name }
                prefs.saveComputers(list)
                renderComputers()
            }
            .setNegativeButton(R.string.computer_cancel, null)
            .show()
    }

    private fun deleteComputer(c: Computer) {
        val list = prefs.computers()
        list.removeAll { it.id == c.id }
        prefs.saveComputers(list)
        if (prefs.activeComputerId == c.id) {
            prefs.activeComputerId = ""
            if (list.isNotEmpty()) {
                activateComputer(list.first())
            } else {
                prefs.url = ""
                prefs.baseUrl = ""
                prefs.token = ""
            }
            resumeBtn.visibility = if (prefs.url.isEmpty()) View.GONE else View.VISIBLE
        }
        renderComputers()
    }

    // ---------- 供页面显示/切换其它电脑（JS 桥） ----------

    /** 给页面的「已配对电脑」列表：只含 id 和名字 */
    fun computersJsonForJs(): String {
        val arr = org.json.JSONArray()
        prefs.computers().forEach { c ->
            arr.put(org.json.JSONObject().apply {
                put("id", c.id)
                put("name", c.name)
            })
        }
        return arr.toString()
    }

    fun activeComputerIdForJs(): String = prefs.activeComputerId

    /** 页面里点了另一台电脑：切过去（会重新加载页面） */
    fun switchComputerFromPage(id: String): Boolean {
        val c = prefs.computers().firstOrNull { it.id == id } ?: return false
        if (c.id == prefs.activeComputerId) return false
        runOnUiThread { switchToComputer(c) }
        return true
    }
}
