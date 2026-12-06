package com.example.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

// ১. নম্বরের ডেটা মডেল (ট্যাগ ও স্ট্যাটাস সহ)
data class PhoneItem(
    val number: String,
    var status: String = "Checking...",
    var tagType: TagType = TagType.PENDING,
    var description: String = ""
) {
    enum class TagType {
        FRESH, TAKEN, PENDING, ERROR, UNKNOWN, AUTH
    }
}

// ২. মূল চেকার ও ম্যানেজার ক্লাস (fb_checker.py login/identify + GraphQL অনুযায়ী)
object VirtualNumberChecker {

    private const val GRAPHQL_URL = "https://www.facebook.com/api/graphql/"
    private const val IDENTIFY_URL = "https://www.facebook.com/login/identify/"

    // Fallback defaults (live tokens fetched from IDENTIFY_URL override these)
    private const val DEFAULT_LSD = "AdS-QY2mYrCcHP7sVf7ynTA6vTc"
    private const val DEFAULT_CIPHER_TEXT =
        "AdAtB3O832KrYgWu2c7Jm2mNWOdAALA9wNFKJ_043RSsW27RSXXjhlBd0Cr8rGn-lIwgDuQU-" +
        "CNQILiqKbqFW0GZop7nLgDVhClntKlePmNpHzT4ESf47v-lTUCNV3L-ikw70LhayHi30trSUJq" +
        "k-Rvmaost-m0CTl60dFiIcbLNhGmQ8uggs-M1wfu04KQJvOQBDLwohSr7f_yRqkDGj98Ra-1S" +
        "2N77k17Fqxu8N84cEWWTyv4qW6ySj7GI7CYYhD8QZDTzMxXcImxAr_Y"
    private const val DEFAULT_JAZOEST = "22291"
    private const val DEFAULT_DOC_ID = "27012969198380071"

    // true -> 0 accounts without error/redirect is treated as FRESH (free)
    // false -> 0 accounts without error/redirect is treated as UNKNOWN
    var treatEmptyAsFree: Boolean = true

    private data class LiveTokens(
        val lsd: String = DEFAULT_LSD,
        val cipherText: String = DEFAULT_CIPHER_TEXT,
        val docId: String = DEFAULT_DOC_ID,
        val jazoest: String = DEFAULT_JAZOEST
    )

    private val liveTokens = AtomicReference(LiveTokens())
    private val cookieStore = ConcurrentHashMap<String, Cookie>()

    @Volatile
    private var lastRefreshMs: Long = 0L
    private val refreshLock = Any()

    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) {
                cookieStore[c.name] = c
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            return cookieStore.values.filter { it.expiresAt >= now }
        }
    }

    private val client = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    // Checked status cache for instant UI rendering across recompositions
    val cachedResults = ConcurrentHashMap<String, PhoneItem>()

    // Optional cookie injection (e.g. from browser / cookies.json)
    fun setCookies(cookiesMap: Map<String, String>, domain: String = ".facebook.com") {
        for ((name, value) in cookiesMap) {
            if (name.isNotBlank()) {
                val cookie = Cookie.Builder()
                    .name(name.trim())
                    .value(value.trim())
                    .domain(domain)
                    .path("/")
                    .build()
                cookieStore[cookie.name] = cookie
            }
        }
    }

    fun clearCookies() {
        cookieStore.clear()
    }

    // ইউজার যেভাবেই নম্বর নিক না কেন (কমা, স্পেস বা লাইন), তা থেকে সঠিক নম্বরগুলো আলাদা করার পার্সার
    fun parseNumbers(rawInput: String): List<String> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<String>()
        val matcher = Pattern.compile("\\d+").matcher(rawInput)
        while (matcher.find()) {
            val d = matcher.group()
            if (d.length >= 7 && !seen.contains(d)) {
                seen.add(d)
                out.add(d)
            }
        }
        // সর্বোচ্চ ১০টি নম্বর ফিল্টার করা (১-১০টি)
        return out.take(10)
    }

    data class CheckResult(
        val status: String, // "free", "taken", "unknown", "error", "auth"
        val tagType: PhoneItem.TagType,
        val description: String,
        val rawJson: String? = null
    )

    // GET /login/identify/ -> refresh lsd, cipher_text, doc_id, jazoest (+ session cookies like datr)
    fun refreshLiveTokens(force: Boolean = false): Boolean {
        synchronized(refreshLock) {
            val now = System.currentTimeMillis()
            if (!force && (now - lastRefreshMs) < 10_000L) {
                return false
            }
            lastRefreshMs = now
        }

        return try {
            val req = Request.Builder()
                .url(IDENTIFY_URL)
                .get()
                .addHeader(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36"
                )
                .addHeader("Accept-Language", "en-US,en;q=0.9")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val html = resp.body?.string().orEmpty()
                if (html.isEmpty()) return false

                val current = liveTokens.get()

                val lsd = Regex("\"LSD\",\\[\\],\\{\"token\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)
                    ?: current.lsd

                val cipher = listOf(
                    Regex("\"cipher_text\"\\s*:\\s*\"([^\"]+)\""),
                    Regex("cipher_text\\s*:\\s*['\"]([^'\"]+)['\"]")
                ).firstNotNullOfOrNull { it.find(html)?.groupValues?.get(1) }
                    ?: current.cipherText

                val docId = listOf(
                    Regex("\"doc_id\"\\s*:\\s*\"(\\d+)\""),
                    Regex("\"docID\"\\s*:\\s*\"(\\d+)\""),
                    Regex("\"doc_id\"\\s*:\\s*(\\d+)")
                ).firstNotNullOfOrNull { it.find(html)?.groupValues?.get(1) }
                    ?: current.docId

                val jazoest = Regex("name=\"jazoest\"\\s+value=\"(\\d+)\"").find(html)?.groupValues?.get(1)
                    ?: current.jazoest

                liveTokens.set(
                    LiveTokens(
                        lsd = lsd,
                        cipherText = cipher,
                        docId = docId,
                        jazoest = jazoest
                    )
                )
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    // একটি নম্বর GraphQL login/identify ফ্লো দিয়ে চেক করার ফাংশন
    fun checkSingleNumberDirect(phone: String): CheckResult {
        val formattedPhone = if (phone.startsWith("+")) phone else "+$phone"
        val tokens = liveTokens.get()

        val variablesObj = JSONObject().apply {
            put(
                "params",
                JSONObject().apply {
                    put("cipher_text", tokens.cipherText)
                    put("context", "recover")
                    put("event_request_id", UUID.randomUUID().toString())
                    put("friend_name", "")
                    put("search_query", formattedPhone)
                    put("waterfall_id", UUID.randomUUID().toString())
                }
            )
        }

        val formBody = FormBody.Builder()
            .add("av", "0")
            .add("__aaid", "0")
            .add("__user", "0")
            .add("__a", "1")
            .add("__req", "5")
            .add("__hs", "20742.HYP:comet_loggedout_pkg.2.1...0")
            .add("dpr", "2")
            .add("__ccg", "EXCELLENT")
            .add("__rev", "1050579926")
            .add("__s", "o3r701:e35cp2:a8v994")
            .add("__hsi", "7697203363611462860")
            .add("__dyn", "7xe6E5q5U5ObwKBAg5S1Dxu13w8CewSwMwNw9G2S0im3y4o0B-q1ew6ywaq0yE6ucw5Mx62G3i1ywOwv89k2C1Fwc60D85m1mzXwae4UaEW0LobrwmE2eUlwhE2FBwxw4BwqEGdwtU2ewbS1LwTwKG2-0VE6O1FwgWzU6PhA6bwlV4A2K7E5y0_8464o1oE0ye3mdw9-")
            .add("__csr", "gGR8qxcyAV1W4Ebv7OkytOluZ25Vp48CB9z8x4Qp194pAmF_GXqbH8V6VmF48lprALCJaXCaByi9pAF9d4JUORpFtxm4uA1bwPVU46vyUN4yem3yy12m2h1quFUK4UaLwFxa2y0IpoqxS581mEc8CA08Qguw44xG6Q0cUwWw9u78ekx0O217wm83wwYw7uw0h_uteQu0su07j80ZS0bCDgixihw0MxAw34E0LOi04y8013wFzw0jD202Oo09D60oqbw0F7w0ilF807q-ii19w61wewU8U0r3wywbVw1QOa85oO")
            .add("__hsdp", "gebY6HgNAH1211wa26C22K8c0rZe0JA9wywx80X80we08Iw8i09Ew0BDw2D81wo")
            .add("__hblp", "0dS0jS0Ao1ckU31wgp83JwfK360PVo2-wdu0Bonwr814Eqwg83Vw1460nS0vW0o62q0QU1O81wobUG2q1axe0vK0Fo6m0oS4U2Bw")
            .add("__sjsp", "gebYuwD4onpaMgwgo2Xo1-82SgC2a24w")
            .add("__comet_req", "15")
            .add("lsd", tokens.lsd)
            .add("jazoest", tokens.jazoest)
            .add("__spin_r", "1050579926")
            .add("__spin_b", "trunk")
            .add("__spin_t", (System.currentTimeMillis() / 1000L).toString())
            .add("__crn", "comet.fbweb.CometCAAAccountSearchRoute")
            .add("qpl_active_flow_ids", "516759801")
            .add("fb_api_caller_class", "RelayModern")
            .add("fb_api_req_friendly_name", "CAAFBAccountSearchViewQuery")
            .add("server_timestamps", "true")
            .add("variables", variablesObj.toString())
            .add("doc_id", tokens.docId)
            .add("fb_api_analytics_tags", "[\"qpl_active_flow_ids=516759801\"]")
            .build()

        val request = Request.Builder()
            .url(GRAPHQL_URL)
            .post(formBody)
            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36")
            .addHeader("Content-Type", "application/x-www-form-urlencoded")
            .addHeader("sec-ch-ua-full-version-list", "\"Chromium\";v=\"155.0.8059.43\", \"Not(A:Brand\";v=\"24.0.0.0\"")
            .addHeader("sec-ch-ua-platform", "\"Windows\"")
            .addHeader("x-fb-navigation-chain", "CAAFBAccountSearchRoot.react,comet.caa.account_recovery.account_search,via_cold_start,1792144816098,553013,,,")
            .addHeader("sec-ch-ua", "\"Chromium\";v=\"155\", \"Not(A:Brand\";v=\"24\"")
            .addHeader("x-fb-friendly-name", "CAAFBAccountSearchViewQuery")
            .addHeader("sec-ch-ua-mobile", "?0")
            .addHeader("sec-ch-ua-model", "\"itel S665L\"")
            .addHeader("x-asbd-id", "359341")
            .addHeader("x-fb-lsd", tokens.lsd)
            .addHeader("sec-ch-prefers-color-scheme", "light")
            .addHeader("sec-ch-ua-platform-version", "\"12.0.0\"")
            .addHeader("origin", "https://www.facebook.com")
            .addHeader("x-requested-with", "mark.via.gp")
            .addHeader("sec-fetch-site", "same-origin")
            .addHeader("sec-fetch-mode", "cors")
            .addHeader("sec-fetch-dest", "empty")
            .addHeader("referer", IDENTIFY_URL)
            .addHeader("accept-language", "en-US,en;q=0.9,my-MM;q=0.8,my;q=0.7,fr-FR;q=0.6,fr;q=0.5")
            .addHeader("priority", "u=1, i")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@use CheckResult("error", PhoneItem.TagType.ERROR, "HTTP ${response.code}")
                }
                val responseString = response.body?.string()
                    ?: return@use CheckResult("error", PhoneItem.TagType.ERROR, "Empty response")

                val json = try {
                    JSONObject(responseString)
                } catch (_: Exception) {
                    return@use CheckResult("error", PhoneItem.TagType.ERROR, "badjson: ${responseString.take(60)}")
                }

                // 1. Top-level GraphQL errors
                val gerrs = json.optJSONArray("errors")
                if (gerrs != null && gerrs.length() > 0) {
                    val parts = mutableListOf<String>()
                    for (i in 0 until gerrs.length()) {
                        val item = gerrs.opt(i)
                        if (item is JSONObject) {
                            val code = item.opt("code") ?: "?"
                            val message = item.optString("message", "")
                            parts.add("[$code] $message")
                        } else if (item != null) {
                            parts.add(item.toString())
                        }
                    }
                    val msg = parts.joinToString(" | ").trim()
                    val low = msg.lowercase()
                    val isAuth = listOf(
                        "logged in", "log in", "login", "session",
                        "checkpoint", "consent", "invalid token", "expired", "auth"
                    ).any { low.contains(it) }

                    return@use if (isAuth) {
                        CheckResult("auth", PhoneItem.TagType.AUTH, msg.take(150), responseString.take(2000))
                    } else {
                        CheckResult("error", PhoneItem.TagType.ERROR, "gql: ${msg.take(140)}", responseString.take(2000))
                    }
                }

                // 2. Normal GraphQL data
                val data = json.optJSONObject("data")
                val search = data?.optJSONObject("caa_ar_fb_account_search")
                if (search == null) {
                    return@use CheckResult("unknown", PhoneItem.TagType.UNKNOWN, "empty graphql data", responseString.take(2000))
                }

                val accounts = search.optJSONArray("accounts")
                val errObj = search.optJSONObject("error_content")
                val desc = errObj?.optString("description", "")?.trim().orEmpty()
                val redirectUri = search.optString("redirect_uri", "").trim()

                val accountCount = accounts?.length() ?: 0
                if (accountCount > 0) {
                    return@use CheckResult("taken", PhoneItem.TagType.TAKEN, "$accountCount account(s)")
                }

                if (desc.isEmpty() && redirectUri.isEmpty()) {
                    return@use if (treatEmptyAsFree) {
                        CheckResult("free", PhoneItem.TagType.FRESH, "0 accounts (no error)")
                    } else {
                        CheckResult("unknown", PhoneItem.TagType.UNKNOWN, "0 accounts (no error)", responseString.take(2000))
                    }
                }

                val dlow = desc.lowercase()
                val freeHints = listOf(
                    "no account", "no results", "couldn't find", "could not find",
                    "not found", "doesn't match", "does not match", "no matching"
                )
                if (freeHints.any { dlow.contains(it) }) {
                    return@use CheckResult("free", PhoneItem.TagType.FRESH, desc)
                }

                val rateHints = listOf(
                    "too many", "try again later", "rate limit",
                    "temporarily blocked", "something went wrong"
                )
                if (rateHints.any { dlow.contains(it) }) {
                    return@use CheckResult("error", PhoneItem.TagType.ERROR, "ratelimit: ${desc.take(100)}", responseString.take(2000))
                }

                if (desc.isNotEmpty()) {
                    return@use CheckResult("unknown", PhoneItem.TagType.UNKNOWN, desc.take(120), responseString.take(2000))
                }

                CheckResult("unknown", PhoneItem.TagType.UNKNOWN, "empty result", responseString.take(2000))
            }
        } catch (e: Exception) {
            CheckResult("error", PhoneItem.TagType.ERROR, "net: ${(e.message ?: "Network error").take(100)}")
        }
    }

    private fun evaluateNumberWithRefresh(formattedNum: String): CheckResult {
        var res = checkSingleNumberDirect(formattedNum)
        if (res.tagType == PhoneItem.TagType.AUTH) {
            refreshLiveTokens(force = true)
            res = checkSingleNumberDirect(formattedNum)
        } else if (res.tagType == PhoneItem.TagType.ERROR) {
            Thread.sleep(1500L)
            res = checkSingleNumberDirect(formattedNum)
        }
        return res
    }

    fun checkSingleNumber(phone: String): String {
        val formattedNum = if (phone.startsWith("+")) phone else "+$phone"
        val res = evaluateNumberWithRefresh(formattedNum)
        return when (res.tagType) {
            PhoneItem.TagType.FRESH -> "fresh"
            PhoneItem.TagType.TAKEN -> "taken"
            PhoneItem.TagType.UNKNOWN -> "unknown"
            PhoneItem.TagType.AUTH -> "auth"
            else -> "error"
        }
    }

    private fun mapTagPair(result: CheckResult): Pair<String, PhoneItem.TagType> {
        return when (result.tagType) {
            PhoneItem.TagType.FRESH -> Pair("Fresh (Free)", PhoneItem.TagType.FRESH)
            PhoneItem.TagType.TAKEN -> Pair("Taken (Used)", PhoneItem.TagType.TAKEN)
            PhoneItem.TagType.UNKNOWN -> Pair("Unknown", PhoneItem.TagType.UNKNOWN)
            PhoneItem.TagType.AUTH -> Pair("Auth Error", PhoneItem.TagType.AUTH)
            else -> Pair("Error", PhoneItem.TagType.ERROR)
        }
    }

    // একটি নম্বরের ট্যাগ ও স্ট্যাটাস অ্যাসিনক্রোনাসলি রিটার্ন করার হেল্পার
    suspend fun checkNumberTag(phone: String): Pair<String, PhoneItem.TagType> = withContext(Dispatchers.IO) {
        val formattedNum = if (phone.startsWith("+")) phone else "+$phone"
        if (liveTokens.get().lsd.isBlank()) {
            refreshLiveTokens(force = false)
        }

        val result = evaluateNumberWithRefresh(formattedNum)
        val tagPair = mapTagPair(result)
        val cleanDigits = phone.replace("[^0-9]".toRegex(), "")
        cachedResults[cleanDigits] = PhoneItem(formattedNum, tagPair.first, tagPair.second, result.description)
        tagPair
    }

    // একসাথে ১-১০টি নম্বর চেক করার ব্যাচ প্রসেসর
    suspend fun processVirtualNumbers(
        rawNumbersInput: String,
        onProgress: (Int, Int, PhoneItem) -> Unit,
        onFinished: (List<PhoneItem>) -> Unit
    ) = withContext(Dispatchers.IO) {
        // শুরুতে login/identify থেকে লাইভ টোকেন ও datr কুকি ফেচ করা
        refreshLiveTokens(force = true)

        val numbers = parseNumbers(rawNumbersInput)
        val checkedList = mutableListOf<PhoneItem>()
        val total = numbers.size

        for ((index, num) in numbers.withIndex()) {
            val formattedNum = if (num.startsWith("+")) num else "+$num"
            val result = evaluateNumberWithRefresh(formattedNum)

            val (statusText, tagType) = mapTagPair(result)
            val item = PhoneItem(formattedNum, statusText, tagType, result.description)
            val cleanDigits = num.replace("[^0-9]".toRegex(), "")
            cachedResults[cleanDigits] = item
            checkedList.add(item)

            withContext(Dispatchers.Main) {
                onProgress(index + 1, total, item)
            }

            if (index < total - 1) {
                delay(400L)
            }
        }

        withContext(Dispatchers.Main) {
            onFinished(checkedList)
        }
    }
}
