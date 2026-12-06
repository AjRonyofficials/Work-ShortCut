package com.example.service

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

// ১. নম্বর বা ইমেইলের ডেটা মডেল
data class PhoneItem(
    val number: String, // ফোন নম্বর অথবা ইমেইল অ্যাড্রেস
    var status: String = "Checking...",
    var tagType: TagType = TagType.PENDING,
    var description: String = ""
) {
    enum class TagType {
        FRESH, TAKEN, PENDING, ERROR, UNKNOWN
    }
}

// ২. ব্যাকগ্রাউন্ড WebView নম্বর ও ইমেইল চেকার
object VirtualNumberChecker {

    private const val IDENTIFY_URL = "https://www.facebook.com/login/identify/"
    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val emailRegex = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")

    // ইনস্ট্যান্ট UI রেন্ডারিংয়ের জন্য ক্যাশ
    val cachedResults = ConcurrentHashMap<String, PhoneItem>()

    // ইনপুট থেকে ফোন নম্বর এবং ইমেইল (সর্বোচ্চ ১০টি) আলাদা করার পার্সার
    fun parseIdentifiers(rawInput: String): List<String> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<String>()

        // ১. আগে ইমেইলগুলো বের করা
        for (match in emailRegex.findAll(rawInput)) {
            val email = match.value.trim().lowercase()
            if (email.isNotEmpty() && !seen.contains(email)) {
                seen.add(email)
                out.add(email)
            }
        }

        // ২. এরপর ফোন নম্বরগুলো বের করা
        val withoutEmails = emailRegex.replace(rawInput, " ")
        val matcher = Pattern.compile("\\d+").matcher(withoutEmails)
        while (matcher.find()) {
            val d = matcher.group()
            if (d.length >= 7 && !seen.contains(d)) {
                seen.add(d)
                out.add(d)
            }
        }

        return out.take(10)
    }

    // আগের নামের সাথে সামঞ্জস্য রাখার জন্য হেল্পার
    fun parseNumbers(rawInput: String): List<String> = parseIdentifiers(rawInput)

    private fun normalizeQuery(identifier: String): String {
        val trimmed = identifier.trim()
        if (trimmed.contains("@")) return trimmed.lowercase()
        val digitsOnly = trimmed.replace(Regex("[^0-9]"), "")
        return if (digitsOnly.isNotEmpty()) "+$digitsOnly" else trimmed
    }

    private fun cacheKey(identifier: String): String {
        val trimmed = identifier.trim().lowercase()
        return if (trimmed.contains("@")) trimmed else trimmed.replace(Regex("[^0-9]"), "")
    }

    data class CheckResult(
        val status: String, // "free", "taken", "unknown", "error"
        val tagType: PhoneItem.TagType,
        val description: String
    )

    // ব্যাকগ্রাউন্ড WebView দিয়ে নম্বর বা ইমেইল চেক করার মূল ফাংশন
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun checkIdentifierWithWebView(
        context: Context,
        identifier: String,
        targetUrl: String = IDENTIFY_URL,
        clearCookiesBeforeCheck: Boolean = true,
        timeoutMs: Long = 18_000L
    ): CheckResult = withContext(Dispatchers.Main) {
        val queryValue = normalizeQuery(identifier)
        val isEmail = queryValue.contains("@")

        if (clearCookiesBeforeCheck) {
            try {
                val cm = CookieManager.getInstance()
                cm.removeAllCookies(null)
                cm.flush()
            } catch (_: Exception) {
            }
        }

        suspendCoroutine { continuation ->
            var isFinished = false
            var isSubmitted = false
            val handler = Handler(Looper.getMainLooper())

            val webView = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.loadsImagesAutomatically = false
                settings.blockNetworkImage = true
                settings.userAgentString = DESKTOP_USER_AGENT
            }

            fun complete(result: CheckResult) {
                if (isFinished) return
                isFinished = true
                handler.removeCallbacksAndMessages(null)
                try {
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.destroy()
                } catch (_: Exception) {
                }
                continuation.resume(result)
            }

            handler.postDelayed({
                complete(CheckResult("error", PhoneItem.TagType.ERROR, "Browser check timed out"))
            }, timeoutMs)

            fun pollForResult(attempt: Int = 0) {
                if (isFinished) return
                if (attempt > 16) {
                    complete(CheckResult("unknown", PhoneItem.TagType.UNKNOWN, "No clear result after submit"))
                    return
                }

                val inspectJs = """
                    (function() {
                        var url = window.location.href || "";
                        var body = document.body ? document.body.innerText : "";
                        return JSON.stringify({ url: url, text: body });
                    })();
                """.trimIndent()

                webView.evaluateJavascript(inspectJs) { rawJson ->
                    if (isFinished) return@evaluateJavascript
                    try {
                        val unwrapped = JSONObject("{\"v\":$rawJson}").optString("v", "{}")
                        val obj = JSONObject(unwrapped)
                        val currentUrl = obj.optString("url", "").lowercase()
                        val text = obj.optString("text", "").lowercase()

                        // ১. TAKEN (অ্যাকাউন্ট পাওয়া গেলে)
                        val isTaken =
                            currentUrl.contains("/recover/initiate") ||
                            currentUrl.contains("/recover/code") ||
                            currentUrl.contains("ars/account_search") ||
                            text.contains("reset your password") ||
                            text.contains("send code via") ||
                            text.contains("how do you want to get the code") ||
                            text.contains("we'll send you a code") ||
                            text.contains("enter security code") ||
                            text.contains("this is my account") ||
                            text.contains("try another way")

                        if (isTaken) {
                            val label = if (isEmail) "Email linked to an account" else "Number linked to an account"
                            complete(CheckResult("taken", PhoneItem.TagType.TAKEN, label))
                            return@evaluateJavascript
                        }

                        // ২. FRESH (অ্যাকাউন্ট না থাকলে)
                        val isFresh =
                            text.contains("no search results") ||
                            text.contains("your search did not return any results") ||
                            text.contains("couldn't find your account") ||
                            text.contains("could not find your account") ||
                            text.contains("no account found") ||
                            text.contains("please try again with other information")

                        if (isFresh) {
                            val label = if (isEmail) "No account found for email (Fresh)" else "No account found for number (Fresh)"
                            complete(CheckResult("free", PhoneItem.TagType.FRESH, label))
                            return@evaluateJavascript
                        }

                        // ৩. ক্যাপচা বা ব্লক
                        if (text.contains("security check") || text.contains("enter the characters") || text.contains("temporarily blocked")) {
                            complete(CheckResult("error", PhoneItem.TagType.ERROR, "Captcha / Rate limited"))
                            return@evaluateJavascript
                        }
                    } catch (_: Exception) {
                    }

                    handler.postDelayed({ pollForResult(attempt + 1) }, 600L)
                }
            }

            fun tryFillAndSubmit(retryCount: Int = 0) {
                if (isFinished || isSubmitted) return
                if (retryCount > 10) {
                    complete(CheckResult("error", PhoneItem.TagType.ERROR, "Search input not found on page"))
                    return
                }

                val safeQuery = JSONObject.quote(queryValue)
                val fillJs = """
                    (function() {
                        var input = document.querySelector('#identify_email, input[name="email"], input[type="text"], input[type="tel"]');
                        if (!input) return "WAITING_INPUT";

                        var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set;
                        if (nativeSetter) {
                            nativeSetter.call(input, $safeQuery);
                        } else {
                            input.value = $safeQuery;
                        }
                        input.dispatchEvent(new Event('input', { bubbles: true }));
                        input.dispatchEvent(new Event('change', { bubbles: true }));

                        var btn = document.querySelector('#did_submit, button[name="did_submit"], button[type="submit"], input[type="submit"]');
                        if (btn) {
                            btn.click();
                            return "SUBMITTED";
                        }
                        if (input.form) {
                            input.form.submit();
                            return "SUBMITTED";
                        }
                        return "NO_BUTTON";
                    })();
                """.trimIndent()

                webView.evaluateJavascript(fillJs) { res ->
                    if (isFinished || isSubmitted) return@evaluateJavascript
                    val state = res?.trim('"') ?: ""
                    if (state == "SUBMITTED") {
                        isSubmitted = true
                        handler.postDelayed({ pollForResult(0) }, 1200L)
                    } else {
                        handler.postDelayed({ tryFillAndSubmit(retryCount + 1) }, 500L)
                    }
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (isFinished) return
                    if (!isSubmitted) {
                        handler.postDelayed({ tryFillAndSubmit(0) }, 400L)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?
                ) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    if (!isSubmitted) {
                        complete(
                            CheckResult(
                                "error",
                                PhoneItem.TagType.ERROR,
                                description ?: "Network/WebView error ($errorCode)"
                            )
                        )
                    }
                }
            }

            webView.loadUrl(targetUrl)
        }
    }

    // আগের ফাংশন নেমের সাথে সামঞ্জস্য
    suspend fun checkNumberWithWebView(
        context: Context,
        phone: String,
        targetUrl: String = IDENTIFY_URL,
        clearCookiesBeforeCheck: Boolean = true,
        timeoutMs: Long = 18_000L
    ): CheckResult = checkIdentifierWithWebView(context, phone, targetUrl, clearCookiesBeforeCheck, timeoutMs)

    private fun mapTagPair(result: CheckResult): Pair<String, PhoneItem.TagType> {
        return when (result.tagType) {
            PhoneItem.TagType.FRESH -> Pair("Fresh (Free)", PhoneItem.TagType.FRESH)
            PhoneItem.TagType.TAKEN -> Pair("Taken (Used)", PhoneItem.TagType.TAKEN)
            PhoneItem.TagType.UNKNOWN -> Pair("Unknown", PhoneItem.TagType.UNKNOWN)
            else -> Pair("Error", PhoneItem.TagType.ERROR)
        }
    }

    // একক নম্বর বা ইমেইল চেক করার হেল্পার
    suspend fun checkNumberTag(
        context: Context,
        phoneOrEmail: String,
        targetUrl: String = IDENTIFY_URL
    ): Pair<String, PhoneItem.TagType> {
        val formattedQuery = normalizeQuery(phoneOrEmail)

        var result = checkIdentifierWithWebView(context, formattedQuery, targetUrl)
        if (result.tagType == PhoneItem.TagType.ERROR) {
            delay(1200L)
            result = checkIdentifierWithWebView(context, formattedQuery, targetUrl)
        }

        val tagPair = mapTagPair(result)
        cachedResults[cacheKey(phoneOrEmail)] =
            PhoneItem(formattedQuery, tagPair.first, tagPair.second, result.description)
        return tagPair
    }

    // একসাথে ১-১০টি নম্বর এবং/অথবা ইমেইল চেক করার ব্যাচ প্রসেসর
    suspend fun processVirtualNumbers(
        context: Context,
        rawNumbersInput: String,
        targetUrl: String = IDENTIFY_URL,
        onProgress: (Int, Int, PhoneItem) -> Unit,
        onFinished: (List<PhoneItem>) -> Unit
    ) {
        val itemsToCheck = parseIdentifiers(rawNumbersInput)
        val checkedList = mutableListOf<PhoneItem>()
        val total = itemsToCheck.size

        for ((index, entry) in itemsToCheck.withIndex()) {
            val formattedQuery = normalizeQuery(entry)

            var result = checkIdentifierWithWebView(context, formattedQuery, targetUrl)
            if (result.tagType == PhoneItem.TagType.ERROR) {
                delay(1200L)
                result = checkIdentifierWithWebView(context, formattedQuery, targetUrl)
            }

            val (statusText, tagType) = mapTagPair(result)
            val item = PhoneItem(formattedQuery, statusText, tagType, result.description)
            cachedResults[cacheKey(entry)] = item
            checkedList.add(item)

            withContext(Dispatchers.Main) {
                onProgress(index + 1, total, item)
            }

            if (index < total - 1) {
                delay(1000L)
            }
        }

        withContext(Dispatchers.Main) {
            onFinished(checkedList)
        }
    }
}
