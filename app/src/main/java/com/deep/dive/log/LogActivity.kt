package com.deep.dive.log

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.deep.dive.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings > Logs > View logs: the list of sessions, and each session's own page (see [LogPage]). The pages are local
 * files; the view has no way to the network. Sharing and deleting are links only the list carries.
 */
class LogActivity : ComponentActivity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled") // The page's filters. Its policy runs only the script we wrote into it.
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = true
            settings.blockNetworkLoads = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url
                    if (url.scheme == "file") return false
                    // Only from the list, whose links are ours; a session's page shows other apps' text.
                    if (url.scheme == ACTION && view.url == LIST) act(url.host.orEmpty(), url.lastPathSegment)
                    return true
                }
            }
        }
        val frame = android.widget.FrameLayout(this)
        frame.addView(web, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(frame)
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (web.url == null || web.url == LIST) finish() else showList()
                }
            },
        )
        showList()
    }

    override fun onDestroy() {
        web.stopLoading()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    private fun showList() {
        lifecycleScope.launch {
            val html = withContext(Dispatchers.IO) {
                LogSetup.flush()
                list(LogStore.sessions(LogSetup.root(this@LogActivity)))
            }
            web.loadDataWithBaseURL(LIST, html, "text/html", "utf-8", LIST)
            web.clearHistory()
        }
    }

    private fun act(what: String, name: String?) {
        lifecycleScope.launch {
            try {
                when (what) {
                    "clear" -> {
                        withContext(Dispatchers.IO) { LogSetup.clear(this@LogActivity) }
                        showList()
                    }
                    "save" -> {
                        val saved = withContext(Dispatchers.IO) { session(name)?.let { LogSetup.save(this@LogActivity, it) } } ?: return@launch
                        toast(tr("Saved to Downloads · $saved", "다운로드 폴더에 저장했어요 · $saved"))
                    }
                    "share" -> startActivity(withContext(Dispatchers.IO) { session(name)?.let { LogSetup.share(this@LogActivity, it) } } ?: return@launch)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("log", "$what failed", e)
                toast(tr("That didn't work. Is the storage full?", "안 됐어요. 저장 공간이 부족한가요?"))
            }
        }
    }

    private fun session(name: String?): File? = LogStore.sessions(LogSetup.root(this)).firstOrNull { it.name == name }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun list(sessions: List<File>): String = buildString {
        append("<!doctype html><html><head><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\"><style>")
        append(LogPage.STYLE)
        append(".row{display:flex;gap:10px;align-items:center;padding:12px;border-bottom:1px solid var(--line)}.row a{color:var(--run);text-decoration:none;padding:8px 0}.row a:first-child{flex:1;font-size:15px}.row small{display:block;color:var(--sub)}p{padding:0 12px;color:var(--sub)}</style></head><body><header><strong>")
        append(LogPage.escape(tr("Logs", "로그"))).append("</strong></header><p>")
        append(
            LogPage.escape(
                tr(
                    "One entry per start of the app, newest first. Save puts one in Downloads as a zip file, to look at later. A log shows what was on your screen: look through it before you share it.",
                    "앱을 시작할 때마다 하나씩, 최신순이에요. 저장을 누르면 나중에 볼 수 있게 다운로드 폴더에 zip 파일로 저장해요. 로그에는 화면에 있던 내용이 들어 있으니 공유하기 전에 확인하세요.",
                ),
            ),
        ).append("</p>")
        if (sessions.isEmpty()) append("<p>").append(LogPage.escape(tr("No logs yet.", "아직 로그가 없어요."))).append("</p>")
        for (s in sessions) {
            val shots = File(s, LogStore.SHOTS).list()?.size ?: 0
            append("<div class=row><a href=\"").append(LogPage.escape(File(s, LogStore.PAGE).toURI().toString())).append("\">")
            append(LogPage.escape(s.name.replace('_', ' '))).append("<small>").append(LogStore.sizeOf(s) / 1024).append(" KB, ")
            append(shots).append(' ').append(LogPage.escape(tr("screenshots", "개 스크린샷"))).append("</small></a>")
            append("<a href=\"").append(ACTION).append("://save/").append(s.name).append("\">").append(LogPage.escape(tr("Save", "저장"))).append("</a>")
            append("<a href=\"").append(ACTION).append("://share/").append(s.name).append("\">").append(LogPage.escape(tr("Share", "공유"))).append("</a></div>")
        }
        if (sessions.isNotEmpty()) {
            append("<div class=row><a style=\"color:var(--err)\" href=\"").append(ACTION).append("://clear/all\">")
            append(LogPage.escape(tr("Delete all logs", "모든 로그 삭제"))).append("</a></div>")
        }
        append("</body></html>")
    }

    private companion object {
        const val ACTION = "vdlog"

        /** A file address, so that the list may link to the sessions' files. */
        const val LIST = "file:///android_asset/logs"
    }
}
