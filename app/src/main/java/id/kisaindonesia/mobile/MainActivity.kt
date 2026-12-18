package id.kisaindonesia.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    // ===== Change this URL if your site ever moves =====
    private val startUrl = "https://kisaindonesia.id/"

    // true  = tombol back/home/recent disembunyikan, menu web menempel di dasar layar
    //         (muncul sebentar saat digeser dari tepi bawah) - seperti game Arrows
    // false = tombol sistem selalu tampil, menu web duduk tepat di atasnya
    private val IMMERSIVE_NAV = true

    // Berapa lama tombol sistem dibiarkan tampil sebelum disembunyikan lagi (milidetik)
    private val NAV_AUTO_HIDE_MS = 5000L

    // true = screenshot dan perekaman layar diblokir di halaman yang cocok dengan
    //        SCREENSHOT_BLOCKED_PATHS, isi app juga disembunyikan dari Recent apps
    // false = screenshot selalu diizinkan di semua halaman
    private val BLOCK_SCREENSHOT = true

    // Halaman (awalan path URL) yang TIDAK boleh di-screenshot / direkam.
    // Halaman lain bebas di-screenshot. Tanda * = satu bagian path apa saja.
    //   listOf("/")                     -> semua halaman diblokir
    //   listOf("/ujian", "/materi")     -> hanya kisaindonesia.id/ujian... dan /materi... diblokir
    //   listOf("/stories/*/chapters")   -> semua chapter dari cerita mana pun diblokir,
    //                                      mis. /stories/kos-ceban/chapters/kos-sepuluh-ribu
    private val SCREENSHOT_BLOCKED_PATHS = listOf("/stories/*/chapters")

    // Halaman yang tarik-ke-bawah-untuk-refresh (pull to refresh) DIMATIKAN.
    // Aturan penulisannya sama dengan SCREENSHOT_BLOCKED_PATHS.
    //   listOf("/messages") -> kisaindonesia.id/messages... tidak bisa ditarik untuk refresh,
    //                          supaya scroll ke atas di chat tidak memicu reload
    //   "/stories/*/chapters/*/editor" -> editor chapter, mis. /stories/83/chapters/980/editor
    private val NO_PULL_REFRESH_PATHS = listOf("/messages", "/stories/*/chapters/*/editor")

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private var pullRefreshAllowed = true
    private lateinit var splashOverlay: View
    private var splashHidden = false

    // State for <input type="file"> uploads
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraImageUri: Uri? = null

    // Pending web permission callbacks waiting on the OS grant
    private var geoOrigin: String? = null
    private var geoCallback: GeolocationPermissions.Callback? = null
    private var webRtcRequest: PermissionRequest? = null

    // ---------- Activity result launchers ----------

    private val initialPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    private val geoPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            geoCallback?.invoke(geoOrigin, granted, false)
            geoCallback = null
            geoOrigin = null
        }

    private val webRtcPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val req = webRtcRequest
            if (req != null) {
                if (result.values.all { it }) req.grant(req.resources) else req.deny()
            }
            webRtcRequest = null
        }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            handleFileChooserResult(result)
        }

    // ---------- Lifecycle ----------

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        // Switch from the launch (splash) theme to the normal app theme
        setTheme(R.style.Theme_KisaApp)
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        // Blokir screenshot / perekaman layar. Dipasang sebelum setContentView agar
        // berlaku sejak frame pertama, lalu diatur ulang setiap pindah halaman
        // (lihat SCREENSHOT_BLOCKED_PATHS). Selain memblokir tangkapan layar, flag ini juga
        // mengosongkan pratinjau app di Recent apps dan mencegah tampilan dilempar ke
        // layar eksternal yang tidak aman (mis. casting).
        val initialUrl = appLinkUrl(intent) ?: startUrl
        updateScreenshotBlock(initialUrl)

        setContentView(R.layout.activity_main)

        setupSystemBars()

        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        splashOverlay = findViewById(R.id.splashOverlay)

        // Safety net: hide the splash after 12s even if the page never reports "finished"
        splashOverlay.postDelayed({ hideSplash() }, 12000)

        requestInitialPermissions()
        configureWebView()

        swipeRefresh.setOnRefreshListener { webView.reload() }
        // Only allow pull-to-refresh when the page is scrolled to the very top
        webView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            swipeRefresh.isEnabled = pullRefreshAllowed && scrollY == 0
        }

        if (savedInstanceState == null) {
            webView.loadUrl(initialUrl)
        } else {
            webView.restoreState(savedInstanceState)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }

    // ---------- Status bar / navigation bar spacing ----------

    /**
     * Sejak targetSdk 35+, Android memaksa tampilan edge-to-edge: konten digambar
     * sampai ke balik status bar dan tombol navigasi.
     *
     * Jarak bawah diambil dari tinggi navigation bar sistem yang sedang berlaku,
     * dan listener ini dipanggil ulang setiap kali bar itu muncul atau menghilang.
     * Hasilnya menu bawah halaman web mengikuti: naik ke atas tombol back/home saat
     * tombolnya tampil, lalu turun mengisi ruang itu saat tombolnya disembunyikan —
     * sama seperti perilaku Google Maps. Jarak atas mengikuti status bar, dan saat
     * keyboard terbuka jarak bawah menyesuaikan tinggi keyboard.
     */
    private fun setupSystemBars() {
        val root = findViewById<View>(android.R.id.content)
        root.setBackgroundColor(Color.WHITE)
        window.decorView.setBackgroundColor(Color.WHITE)

        // Android 15+ memasang scrim gelap sendiri di belakang tombol tiga-tombol saat
        // app menggambar edge-to-edge, menimpa warna apa pun yang kita set. Dua baris
        // ini mematikannya, sehingga latar putih di bawahnya yang terlihat.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        // Android 14 ke bawah masih mematuhi warna bar secara langsung.
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }

        val controller = WindowCompat.getInsetsController(window, window.decorView)

        // Latar putih -> ikon jam, sinyal, baterai, dan tombol navigasi dibuat gelap
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true

        if (IMMERSIVE_NAV) {
            // BEHAVIOR_DEFAULT (bukan TRANSIENT): saat digeser dari tepi bawah, tombol
            // sistem muncul sebagai bar sungguhan yang mengambil ruang layout, sehingga
            // menu web ikut terdorong naik ke atasnya.
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            // Saat bar sedang beranimasi, biarkan callback animasi di bawah yang
            // mengatur jarak, supaya menu bergerak seiring tombol - bukan melompat.
            if (!barsAnimating) applyBarPadding(view, insets)

            if (IMMERSIVE_NAV) {
                val navVisible = insets.isVisible(WindowInsetsCompat.Type.navigationBars())
                val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
                scheduleHideNav(navVisible && !imeVisible)
            }

            WindowInsetsCompat.CONSUMED
        }

        // Menyamakan gerakan menu dengan animasi masuk/keluar bar sistem.
        ViewCompat.setWindowInsetsAnimationCallback(
            root,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {

                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    barsAnimating = true
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    applyBarPadding(root, insets)
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    barsAnimating = false
                    ViewCompat.requestApplyInsets(root)
                }
            }
        )

        ViewCompat.requestApplyInsets(root)
    }

    private var barsAnimating = false

    /** Memberi jarak setinggi bar sistem (atau keyboard, mana yang lebih tinggi). */
    private fun applyBarPadding(view: View, insets: WindowInsetsCompat) {
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
    }

    /** Menyembunyikan tombol sistem lagi beberapa detik setelah ia dimunculkan. */
    private fun scheduleHideNav(enable: Boolean) {
        val root = findViewById<View>(android.R.id.content)
        root.removeCallbacks(hideNavRunnable)
        if (enable) root.postDelayed(hideNavRunnable, NAV_AUTO_HIDE_MS)
    }

    private val hideNavRunnable = Runnable {
        WindowCompat.getInsetsController(window, window.decorView)
            .hide(WindowInsetsCompat.Type.navigationBars())
    }

    // ---------- Permissions ----------

    private fun requestInitialPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        // No media/storage permission on Android 10+: uploads go through the system
        // file picker and DownloadManager can write to Downloads without permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Needed so DownloadManager's "download complete" notification can show
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val toRequest = perms.filter { !hasPermission(it) }
        if (toRequest.isNotEmpty()) {
            initialPermissionLauncher.launch(toRequest.toTypedArray())
        }
    }

    // ---------- WebView setup ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.setGeolocationEnabled(true)
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.mediaPlaybackRequiresUserGesture = false
        s.javaScriptCanOpenWindowsAutomatically = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) s.safeBrowsingEnabled = true
        s.userAgentString = s.userAgentString + " KisaApp/1.0"

        WebView.setWebContentsDebuggingEnabled(true)

        webView.webViewClient = createWebViewClient()
        webView.webChromeClient = createWebChromeClient()

        // Any file the website triggers a download for (PDF, image, invoice, etc.)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            startDownload(url, userAgent, contentDisposition, mimetype)
        }
    }

    // ---------- Downloads ----------

    private fun startDownload(url: String, userAgent: String?, contentDisposition: String?, mimetype: String?) {
        // File yang dibuat website sebagai data URL (base64) tidak bisa diambil
        // DownloadManager, jadi isinya langsung kita simpan sendiri
        if (url.startsWith("data:")) {
            saveDataUrl(url, contentDisposition, mimetype)
            return
        }
        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
            val cookie = CookieManager.getInstance().getCookie(url)

            val request = DownloadManager.Request(Uri.parse(url)).apply {
                if (!cookie.isNullOrEmpty()) addRequestHeader("Cookie", cookie)
                addRequestHeader("User-Agent", userAgent ?: webView.settings.userAgentString)
                setMimeType(
                    mimetype?.takeIf { it.isNotBlank() }
                        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                            MimeTypeMap.getFileExtensionFromUrl(url)
                        ) ?: "application/octet-stream"
                )
                setDescription("Downloading $fileName")
                setTitle(fileName)
                // Shows progress while downloading and a notification when it's done
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }

            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            Toast.makeText(this, "Downloading $fileName", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Download failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // data:[<mime>][;base64],<isi> -> disimpan ke folder Download
    private fun saveDataUrl(url: String, contentDisposition: String?, mimetype: String?) {
        val comma = url.indexOf(',')
        if (comma < 0) {
            Toast.makeText(this, "Download failed: invalid file", Toast.LENGTH_SHORT).show()
            return
        }
        val header = url.substring(5, comma)
        val mime = header.substringBefore(';').ifBlank { null }
            ?: mimetype?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"
        val fileName = dataUrlFileName(contentDisposition, mime)

        Toast.makeText(this, "Downloading $fileName", Toast.LENGTH_SHORT).show()
        Thread {
            val saved = try {
                val payload = url.substring(comma + 1)
                val bytes = if (header.endsWith(";base64")) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    Uri.decode(payload).toByteArray()
                }
                writeToDownloads(fileName, mime, bytes)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                val msg = if (saved != null) "Tersimpan di Download/$saved" else "Download failed"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun dataUrlFileName(contentDisposition: String?, mime: String): String {
        val fromHeader = contentDisposition
            ?.let { Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?").find(it)?.groupValues?.get(1) }
            ?.let { Uri.decode(it).substringAfterLast('/').trim() }
            ?.takeIf { it.isNotEmpty() }
        if (fromHeader != null) return fromHeader
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "Kisa_$stamp.$ext"
    }

    /** Menyimpan file ke folder Download, mengembalikan nama file yang dipakai. */
    private fun writeToDownloads(fileName: String, mime: String, bytes: ByteArray): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Cannot create file")
            try {
                contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
            return fileName
        }
        // Android 9 ke bawah: tulis langsung (butuh WRITE_EXTERNAL_STORAGE)
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var file = File(dir, fileName)
        var n = 1
        while (file.exists()) {
            file = File(dir, "$base ($n)$ext")
            n++
        }
        file.writeBytes(bytes)
        MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf(mime), null)
        return file.name
    }

    private fun createWebViewClient() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (url.startsWith("http://") || url.startsWith("https://")) return false
            if (url.startsWith("data:")) {
                saveDataUrl(url, null, null)
                return true
            }
            // tel:, mailto:, whatsapp:, geo:, intent: ... hand off to the system
            return try {
                startActivity(Intent(Intent.ACTION_VIEW, request.url))
                true
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "No app can open this link", Toast.LENGTH_SHORT).show()
                true
            }
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            updateScreenshotBlock(url)
            updatePullRefresh(url)
        }

        // Juga terpanggil saat situs pindah halaman tanpa reload (history.pushState)
        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            updateScreenshotBlock(url)
            updatePullRefresh(url)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            swipeRefresh.isRefreshing = false
            hideSplash()
        }
    }

    private fun createWebChromeClient() = object : WebChromeClient() {

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            progressBar.progress = newProgress
            progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
        }

        // GPS / navigator.geolocation
        override fun onGeolocationPermissionsShowPrompt(
            origin: String,
            callback: GeolocationPermissions.Callback
        ) {
            if (hasLocationPermission()) {
                callback.invoke(origin, true, false)
            } else {
                geoOrigin = origin
                geoCallback = callback
                geoPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        }

        // Camera / mic via getUserMedia (WebRTC, live camera stream)
        override fun onPermissionRequest(request: PermissionRequest) {
            val needed = mutableListOf<String>()
            request.resources.forEach { res ->
                when (res) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                        if (!hasPermission(Manifest.permission.CAMERA)) needed.add(Manifest.permission.CAMERA)
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) needed.add(Manifest.permission.RECORD_AUDIO)
                }
            }
            if (needed.isEmpty()) {
                request.grant(request.resources)
            } else {
                webRtcRequest = request
                webRtcPermissionLauncher.launch(needed.toTypedArray())
            }
        }

        // <input type="file"> uploads, with an option to take a photo
        override fun onShowFileChooser(
            webView: WebView?,
            callback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = callback
            openFileChooser(fileChooserParams)
            return true
        }
    }

    // ---------- File chooser + camera capture ----------

    private fun openFileChooser(params: WebChromeClient.FileChooserParams?) {
        val acceptTypes = params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
        val allowMultiple =
            params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE

        val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (acceptTypes.size == 1) acceptTypes[0] else "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
            if (acceptTypes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes.toTypedArray())
        }

        val cameraIntent = createCameraIntent()

        val chooser = Intent(Intent.ACTION_CHOOSER).apply {
            putExtra(Intent.EXTRA_INTENT, contentIntent)
            putExtra(Intent.EXTRA_TITLE, "Select a file or take a photo")
            if (cameraIntent != null) {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cameraIntent))
            }
        }

        try {
            fileChooserLauncher.launch(chooser)
        } catch (e: Exception) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
            Toast.makeText(this, "Cannot open the file picker", Toast.LENGTH_SHORT).show()
        }
    }

    private fun createCameraIntent(): Intent? {
        if (!hasPermission(Manifest.permission.CAMERA)) return null
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (intent.resolveActivity(packageManager) == null) return null
        val photoFile = try { createImageFile() } catch (e: Exception) { return null }
        cameraImageUri = FileProvider.getUriForFile(
            this, "${applicationContext.packageName}.fileprovider", photoFile
        )
        intent.putExtra(MediaStore.EXTRA_OUTPUT, cameraImageUri)
        return intent
    }

    private fun createImageFile(): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(cacheDir, "camera").apply { if (!exists()) mkdirs() }
        return File(dir, "IMG_$stamp.jpg")
    }

    private fun handleFileChooserResult(result: ActivityResult) {
        val cb = filePathCallback ?: return
        var results: Array<Uri>? = null
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            when {
                data?.dataString != null -> results = arrayOf(Uri.parse(data.dataString))
                data?.clipData != null -> {
                    val clip = data.clipData!!
                    results = Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                }
                cameraImageUri != null -> results = arrayOf(cameraImageUri!!)
            }
        }
        cb.onReceiveValue(results)
        filePathCallback = null
        cameraImageUri = null
    }

    // ---------- Screenshot block per halaman ----------

    private fun shouldBlockScreenshot(url: String?): Boolean =
        BLOCK_SCREENSHOT && matchesAnyPath(url, blockedPathPatterns)

    private val blockedPathPatterns by lazy { toPathPatterns(SCREENSHOT_BLOCKED_PATHS) }

    private fun updateScreenshotBlock(url: String?) {
        if (shouldBlockScreenshot(url)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // ---------- Pull to refresh per halaman ----------

    private val noPullRefreshPatterns by lazy { toPathPatterns(NO_PULL_REFRESH_PATHS) }

    private fun updatePullRefresh(url: String?) {
        pullRefreshAllowed = !matchesAnyPath(url, noPullRefreshPatterns)
        if (!pullRefreshAllowed) {
            swipeRefresh.isRefreshing = false
            swipeRefresh.isEnabled = false
        } else {
            swipeRefresh.isEnabled = webView.scrollY == 0
        }
    }

    // ---------- Helpers ----------

    // "/stories/*/chapters" -> ^/stories/[^/]+/chapters (dicocokkan dari awal path)
    private fun toPathPatterns(paths: List<String>) = paths.map { pattern ->
        Regex("^" + pattern.split("*").joinToString("[^/]+") { Regex.escape(it) })
    }

    private fun matchesAnyPath(url: String?, patterns: List<Regex>): Boolean {
        val path = url?.let { Uri.parse(it).path }?.ifEmpty { "/" } ?: "/"
        return patterns.any { it.containsMatchIn(path) }
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun hasLocationPermission() =
        hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun hideSplash() {
        if (splashHidden) return
        splashHidden = true
        splashOverlay.animate()
            .alpha(0f)
            .setDuration(350)
            .withEndAction { splashOverlay.visibility = View.GONE }
            .start()
    }

    // App sudah terbuka lalu link /stories... diklik lagi dari WhatsApp, browser, dll.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        appLinkUrl(intent)?.let { webView.loadUrl(it) }
    }

    /** URL kisaindonesia.id dari App Link yang membuka app, atau null kalau dibuka biasa. */
    private fun appLinkUrl(intent: Intent?): String? {
        val uri = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return null
        if (uri.scheme != "https" || uri.host != Uri.parse(startUrl).host) return null
        return uri.toString()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Sembunyikan lagi tombol sistem setelah app kembali ke depan
        if (hasFocus && IMMERSIVE_NAV) {
            WindowCompat.getInsetsController(window, window.decorView)
                .hide(WindowInsetsCompat.Type.navigationBars())
        }
    }

    override fun onPause() { super.onPause(); webView.onPause() }
    override fun onResume() { super.onResume(); webView.onResume() }
    override fun onDestroy() { webView.destroy(); super.onDestroy() }
}
