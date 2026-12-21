package com.newoether.agora.tool

import android.annotation.SuppressLint
import android.app.Application
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolFunction
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.api.ToolProperty
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * Fork: agent-driven built-in browser tool. Off by default (ctx.browserEnabled).
 *
 * One in-app WebView session on the main thread renders pages with JavaScript. The model can
 * open URLs, read visible text, click elements, type into inputs, go back and scroll.
 */
class BrowserToolProvider(private val app: Application) : ToolProvider {
    private val session = BrowserSession(app)

    override fun handles(name: String): Boolean = BuiltInToolNames.canonical(name) in TOOL_NAMES

    override fun definitions(ctx: GenerationContext): List<ToolDefinition> {
        if (!ctx.browserEnabled) return emptyList()
        return listOf(
            def(
                "browser_open",
                "Open a URL in the built-in browser (JavaScript is rendered). Waits for the page to load and returns the final URL, title and visible page text.",
                mapOf(
                    "url" to ToolProperty("string", "Absolute http(s) URL to open."),
                    "wait_ms" to ToolProperty("integer", "Extra wait after load for scripts to settle, up to 10000 ms (default 500)."),
                    "max_chars" to ToolProperty("integer", "Maximum characters of page text to return (default 6000, max 20000)."),
                ),
                listOf("url"),
            ),
            def(
                "browser_read",
                "Read the current page's visible text (or the text of one element for a CSS selector).",
                mapOf(
                    "selector" to ToolProperty("string", "Optional CSS selector to read one element instead of the whole body."),
                    "max_chars" to ToolProperty("integer", "Maximum characters to return (default 6000, max 20000)."),
                ),
            ),
            def(
                "browser_click",
                "Click the first element matching a CSS selector on the current page.",
                mapOf("selector" to ToolProperty("string", "CSS selector of the element to click.")),
                listOf("selector"),
            ),
            def(
                "browser_type",
                "Type text into the first input, textarea or contenteditable element matching a CSS selector, optionally pressing Enter and submitting the form after.",
                mapOf(
                    "selector" to ToolProperty("string", "CSS selector of the input element."),
                    "text" to ToolProperty("string", "Text to enter."),
                    "submit" to ToolProperty("boolean", "Submit after typing (Enter key and form submit)."),
                ),
                listOf("selector", "text"),
            ),
            def(
                "browser_back",
                "Go back to the previous page in the built-in browser.",
                emptyMap(),
            ),
            def(
                "browser_scroll",
                "Scroll the current page by a number of CSS pixels (positive scrolls down).",
                mapOf("pixels" to ToolProperty("integer", "Pixels to scroll (default 600).")),
            ),
        )
    }

    private fun def(
        name: String,
        description: String,
        properties: Map<String, ToolProperty>,
        required: List<String> = emptyList(),
    ) = ToolDefinition(
        function = ToolFunction(
            name = name,
            description = description,
            parameters = ToolParameters(properties = properties, required = required),
        ),
    )

    override suspend fun execute(name: String, arguments: String, ctx: GenerationContext): String =
        executeOneShotResult(name, arguments, ctx).text

    override suspend fun executeOneShotResult(
        name: String,
        arguments: String,
        ctx: GenerationContext,
    ): ToolExecutionResult {
        if (!ctx.browserEnabled) return ToolExecutionResult(text = "Browser tool is disabled", isError = true)
        val canonical = BuiltInToolNames.canonical(name)
        require(canonical in TOOL_NAMES) { "Unknown browser tool: $name" }
        val obj: JsonObject = try {
            Json.parseToJsonElement(arguments.ifBlank { "{}" }).jsonObject
        } catch (_: Exception) {
            JsonObject(emptyMap())
        }
        return try {
            val text = when (canonical) {
                "browser_open" -> session.open(
                    url = requireNotNull(obj.str("url")) { "url is required" },
                    waitMs = (obj.str("wait_ms")?.toIntOrNull() ?: 500).coerceIn(0, 10_000),
                    maxChars = (obj.str("max_chars")?.toIntOrNull() ?: DEFAULT_MAX_CHARS).coerceIn(200, 20_000),
                )
                "browser_read" -> session.read(
                    selector = obj.str("selector"),
                    maxChars = (obj.str("max_chars")?.toIntOrNull() ?: DEFAULT_MAX_CHARS).coerceIn(200, 20_000),
                )
                "browser_click" -> session.click(requireNotNull(obj.str("selector")) { "selector is required" })
                "browser_type" -> session.type(
                    selector = requireNotNull(obj.str("selector")) { "selector is required" },
                    text = obj.str("text") ?: "",
                    submit = obj.str("submit")?.toBooleanStrictOrNull() == true,
                )
                "browser_back" -> session.back()
                "browser_scroll" -> session.scroll((obj.str("pixels")?.toIntOrNull() ?: 600).coerceIn(-10_000, 10_000))
                else -> "Unknown browser tool: $canonical"
            }
            ToolExecutionResult(text = text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolExecutionResult(
                text = "Browser error: ${error.message ?: error.javaClass.simpleName}",
                isError = true,
            )
        }
    }

    private fun JsonObject.str(key: String): String? {
        val element = this[key] as? JsonPrimitive ?: return null
        if (element is JsonNull) return null
        return element.content.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val DEFAULT_MAX_CHARS = 6000
        private val TOOL_NAMES = setOf(
            "browser_open", "browser_read", "browser_click",
            "browser_type", "browser_back", "browser_scroll",
        )
    }
}

/** Single offscreen WebView session. All WebView calls stay on the main thread. */
private class BrowserSession(private val app: Application) {
    private val mutex = Mutex()
    private var webView: WebView? = null
    private var navigationSignal: CompletableDeferred<Boolean>? = null

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureView(): WebView {
        webView?.let { return it }
        val view = WebView(app)
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.useWideViewPort = true
        view.settings.loadWithOverviewMode = true
        view.webChromeClient = WebChromeClient()
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                navigationSignal?.complete(true)
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    navigationSignal?.complete(false)
                }
            }
        }
        // Offscreen layout: give the view a real size so pages lay out their text.
        val metrics = app.resources.displayMetrics
        val width = (metrics.widthPixels.takeIf { it > 0 } ?: 1080).coerceIn(360, 1440)
        val height = (metrics.heightPixels.takeIf { it > 0 } ?: 1920).coerceIn(640, 3200)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
        webView = view
        return view
    }

    private suspend fun loadAndWait(view: WebView, url: String): Boolean {
        val signal = CompletableDeferred<Boolean>()
        navigationSignal = signal
        view.loadUrl(url)
        return withTimeout(25_000) { signal.await() }
    }

    private suspend fun eval(view: WebView, js: String): String =
        suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(js) { raw ->
                if (continuation.isActive) continuation.resume(decodeJsValue(raw))
            }
        }

    private fun decodeJsValue(raw: String?): String {
        if (raw == null || raw == "null" || raw == "undefined") return ""
        return try {
            JSONTokener(raw).nextValue()?.toString() ?: ""
        } catch (_: Exception) {
            raw
        }
    }

    private fun clip(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text
        else text.take(maxChars) + "\n...[truncated " + (text.length - maxChars) + " chars]"

    private suspend fun snapshot(view: WebView, maxChars: Int): String {
        val title = view.title.orEmpty()
        val url = view.url.orEmpty()
        val text = eval(view, BODY_TEXT_JS).trim()
        return buildString {
            append("URL: ").append(url).append('\n')
            if (title.isNotBlank()) append("Title: ").append(title).append('\n')
            append("Text:\n")
            append(clip(text, maxChars))
        }
    }

    private suspend fun awaitPossibleNavigation(view: WebView, previousUrl: String) {
        val signal = CompletableDeferred<Boolean>()
        navigationSignal = signal
        var changed = false
        var waited = 0L
        while (waited < 2500L) {
            if (view.url.orEmpty() != previousUrl) {
                changed = true
                break
            }
            delay(100)
            waited += 100
        }
        if (changed) {
            withTimeoutOrNull(20_000) { signal.await() }
        } else {
            delay(400)
        }
    }

    suspend fun open(url: String, waitMs: Long, maxChars: Int): String = mutex.withLock {
        require(url.startsWith("http://") || url.startsWith("https://")) { "Only http(s) URLs are supported" }
        withContext(Dispatchers.Main.immediate) {
            val view = ensureView()
            val ok = loadAndWait(view, url)
            if (!ok) error("Failed to load $url")
            if (waitMs > 0) delay(waitMs)
            snapshot(view, maxChars)
        }
    }

    suspend fun read(selector: String?, maxChars: Int): String = mutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            val view = ensureView()
            if (selector.isNullOrBlank()) {
                snapshot(view, maxChars)
            } else {
                val js = "(function(){try{var el=document.querySelector(" + JSONObject.quote(selector) +
                    ");if(!el)return 'NOT_FOUND';return (el.innerText||el.textContent||'');}catch(e){return 'ERROR: '+e.message;}})()"
                val result = eval(view, js)
                when {
                    result == "NOT_FOUND" -> "No element matches selector: $selector"
                    result.startsWith("ERROR") -> "Read failed: $result"
                    else -> "Selector: $selector\nText:\n" + clip(result.trim(), maxChars)
                }
            }
        }
    }

    suspend fun click(selector: String): String = mutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            val view = ensureView()
            val before = view.url.orEmpty()
            val quoted = JSONObject.quote(selector)
            val js = "(function(){try{var el=document.querySelector($quoted);if(!el)return 'NOT_FOUND';" +
                "el.scrollIntoView({block:'center'});el.click();" +
                "return 'CLICKED '+(el.tagName||'')+' '+((el.innerText||'').slice(0,100));}catch(e){return 'ERROR: '+e.message;}})()"
            val result = eval(view, js)
            when {
                result == "NOT_FOUND" -> "No element matches selector: $selector"
                result.startsWith("ERROR") -> "Click failed: $result"
                else -> {
                    awaitPossibleNavigation(view, before)
                    snapshot(view, 6000)
                }
            }
        }
    }

    suspend fun type(selector: String, text: String, submit: Boolean): String = mutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            val view = ensureView()
            val before = view.url.orEmpty()
            val quotedSel = JSONObject.quote(selector)
            val quotedText = JSONObject.quote(text)
            val submitLiteral = if (submit) "true" else "false"
            val js = "(function(){try{var el=document.querySelector($quotedSel);if(!el)return 'NOT_FOUND';" +
                "el.focus();var val=$quotedText;" +
                "if('value' in el){var proto=(el instanceof HTMLTextAreaElement)?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;" +
                "var desc=Object.getOwnPropertyDescriptor(proto,'value');if(desc&&desc.set){desc.set.call(el,val);}else{el.value=val;}" +
                "el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));}" +
                "else{el.textContent=val;el.dispatchEvent(new InputEvent('input',{bubbles:true}));}" +
                "if($submitLiteral){var opts={key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true};" +
                "el.dispatchEvent(new KeyboardEvent('keydown',opts));el.dispatchEvent(new KeyboardEvent('keypress',opts));" +
                "el.dispatchEvent(new KeyboardEvent('keyup',opts));" +
                "if(el.form){try{if(el.form.requestSubmit){el.form.requestSubmit();}else{el.form.submit();}}catch(e){}}}" +
                "return 'TYPED';}catch(e){return 'ERROR: '+e.message;}})()"
            val result = eval(view, js)
            when {
                result == "NOT_FOUND" -> "No element matches selector: $selector"
                result.startsWith("ERROR") -> "Type failed: $result"
                else -> {
                    if (submit) awaitPossibleNavigation(view, before) else delay(200)
                    snapshot(view, 6000)
                }
            }
        }
    }

    suspend fun back(): String = mutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            val view = ensureView()
            if (!view.canGoBack()) {
                "No previous page in the browser session."
            } else {
                val signal = CompletableDeferred<Boolean>()
                navigationSignal = signal
                view.goBack()
                withTimeoutOrNull(20_000) { signal.await() }
                snapshot(view, 6000)
            }
        }
    }

    suspend fun scroll(pixels: Int): String = mutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            val view = ensureView()
            val js = "(function(){try{window.scrollBy(0,$pixels);" +
                "return 'scrollY='+window.scrollY+' pageHeight='+document.documentElement.scrollHeight;" +
                "}catch(e){return 'ERROR: '+e.message;}})()"
            eval(view, js)
        }
    }

    companion object {
        private const val BODY_TEXT_JS =
            "(function(){try{var b=document.body;var t=b?(b.innerText||''):'';" +
                "if(!t&&document.documentElement)t=document.documentElement.textContent||'';" +
                "return t||'';}catch(e){return '';}})()"
    }
}
