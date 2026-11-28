package `is`.xyz.mpv

import android.content.Context
import android.util.AttributeSet
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView

// Contains only the essential code needed to get a picture on the screen

abstract class BaseMPVView(context: Context, attrs: AttributeSet) : SurfaceView(context, attrs), SurfaceHolder.Callback {
    /**
     * Initialize libmpv.
     *
     * Call this once before the view is shown.
     *
     * 双 create 保护（22:19:10 闪退）：新页面 onCreate 先于旧页面 onDestroy 跑，
     * 旧 mpv 句柄还在时直接 MPVLib.create() 会 die（"mpv is already initialized"，
     * JNI 层 g_mpv 非空就 die）。所以先销毁旧句柄再创建；归属权记在 activeView
     * 上，旧页面稍后 onDestroy 时见归属权已转移就不再销毁，否则会杀掉新页面的 mpv。
     */
    fun initialize(configDir: String, cacheDir: String) {
        if (initialized) destroy()
        if (activeView != null && activeView !== this) {
            // 旧页面还没 onDestroy：先把它的句柄拆掉，再创建新的
            MPVLib.destroy()
        }
        MPVLib.create(context.applicationContext)
        activeView = this

        /* set normal options (user-supplied config can override) */
        MPVLib.setOptionString("config", "yes")
        MPVLib.setOptionString("config-dir", configDir)
        for (opt in arrayOf("gpu-shader-cache-dir", "icc-cache-dir"))
            MPVLib.setOptionString(opt, cacheDir)
        initOptions()

        MPVLib.init()

        /* set hardcoded options */
        postInitOptions()
        // could mess up VO init before surfaceCreated() is called
        MPVLib.setOptionString("force-window", "no")
        // 播完后保持 idle（不要用 once）：once 会让 mpv 在播完后直接退出，
        // END_FILE 回调里异步 post 的 loadfile 可能落在已退出的 core 上，
        // 自动切歌就丢了；yes 让播完后停在 idle，随时可以 load 下一个。
        // 代价：后台播放服务不再靠 SHUTDOWN 自停，仍由播放器 onDestroy 在退出时停。
        MPVLib.setOptionString("idle", "yes")

        holder.addCallback(this)
        observeProperties()
        initialized = true
    }

    /**
     * Deinitialize libmpv.
     *
     * Call this once before the view is destroyed.
     * 归属权已转给新页面时不销毁：新页面 initialize() 里已经先 destroy 再 create，
     * 这里再 destroy 会杀掉新页面的 mpv。
     */
    fun destroy() {
        if (!initialized) return
        initialized = false
        // Disable surface callbacks to avoid using uninitialized mpv state
        holder.removeCallback(this)

        if (activeView === this) {
            activeView = null
            MPVLib.destroy()
        }
    }

    protected abstract fun initOptions()
    protected abstract fun postInitOptions()

    protected abstract fun observeProperties()

    private var filePath: String? = null

    // 本 view 是否已 initialize（调过 destroy 后复位）；同一 view 重复 initialize 时先 destroy
    private var initialized = false

    /**
     * Play a file. If the surface is already attached (a file is playing or
     * mpv is idle after one), issue loadfile immediately; otherwise remember
     * the path and let surfaceCreated() load it once the surface appears.
     * The old code only stored the path, so playNext()/playPrev() (and the
     * EOF auto-advance) only changed the title — the video never switched,
     * because surfaceCreated() never fires again for an existing surface.
     */
    fun playFile(filePath: String) {
        this.filePath = filePath
        if (holder.surface.isValid) {
            MPVLib.command(arrayOf("loadfile", filePath))
            this.filePath = null
        }
    }

    private var voInUse: String = "gpu"

    /**
     * Sets the VO to use.
     * It is automatically disabled/enabled when the surface dis-/appears.
     */
    fun setVo(vo: String) {
        voInUse = vo
        MPVLib.setOptionString("vo", vo)
    }

    // Surface callbacks

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // 句柄已转给新页面时，旧页面的 surface 回调不再碰 mpv，否则会改掉新页面的画面尺寸
        if (activeView !== this) return
        MPVLib.setPropertyString("android-surface-size", "${width}x$height")
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (activeView !== this) return
        Log.w(TAG, "attaching surface")
        MPVLib.attachSurface(holder.surface)
        // This forces mpv to render subs/osd/whatever into our surface even if it would ordinarily not
        MPVLib.setOptionString("force-window", "yes")

        if (filePath != null) {
            MPVLib.command(arrayOf("loadfile", filePath as String))
            filePath = null
        } else {
            // We disable video output when the context disappears, enable it back
            MPVLib.setPropertyString("vo", voInUse)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // 句柄已转给新页面时，旧页面的 surface 销毁不能 detach，否则会拆掉新页面的画面
        if (activeView !== this) return
        Log.w(TAG, "detaching surface")
        MPVLib.setPropertyString("vo", "null")
        MPVLib.setPropertyString("force-window", "no")
        // Note that before calling detachSurface() we need to be sure that libmpv
        // is done using the surface.
        // FIXME: There could be a race condition here, because I don't think
        // setting a property will wait for VO deinit.
        MPVLib.detachSurface()
    }

    companion object {
        private const val TAG = "mpv"

        // 当前持有 mpv 句柄的 view（libmpv 进程内只有一个全局句柄）；
        // 新页面 initialize 时接管，旧页面 destroy 时见不是自己就不销毁。
        // 只在主线程（onCreate/onDestroy/surface 回调）读写。
        @Volatile
        private var activeView: BaseMPVView? = null
    }
}
