package com.example.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import java.util.regex.Pattern

// ═══════════════════════════════════════════════════════════════
//  1. ডেটা মডেল
// ═══════════════════════════════════════════════════════════════
data class PhoneItem(
    val number: String,
    var status: String = "Checking...",
    var tagType: TagType = TagType.PENDING,
    var description: String = ""
) {
    enum class TagType { FRESH, TAKEN, PENDING, ERROR, UNKNOWN, AUTH }
}

// ═══════════════════════════════════════════════════════════════
//  2. মূল চেকার (Python v2 এর লজিকের হুবহু পোর্ট)
// ═══════════════════════════════════════════════════════════════
object VirtualNumberChecker {

    private const val GRAPHQL_URL  = "https://www.facebook.com/api/graphql/"
    private const val IDENTIFY_URL = "https://www.facebook.com/login/identify/"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36"

    // Fallback defaults (live fetch fail হলে এগুলো ব্যবহার হবে)
    private const val DEFAULT_LSD    = "AdS-QY2mYrCcHP7sVf7ynTA6vTc"
    private const val DEFAULT_CIPHER =
        "AdAtB3O832KrYgWu2c7Jm2mNWOdAALA9wNFKJ_043RSsW27RSXXjhlBd0Cr8rGn-lIwgDuQU-" +
        "CNQILiqKbqFW0GZop7nLgDVhClntKlePmNpHzT4ESf47v-lTUCNV3L-ikw70LhayHi30trSUJq" +
        "k-Rvmaost-m0CTl60dFiIcbLNhGmQ8uggs-M1wfu04KQJvOQBDLwohSr7f_yRqkDGj98Ra-1S" +
        "2N77k17Fqxu8N84cEWWTyv4qW6ySj7GI7CYYhD8QZDTzMxXcImxAr_Y"
    private const val DEFAULT_DOC_ID = "27012969198380071"

    // Live token state
    private data class LiveTokens(
        val lsd: String    = DEFAULT_LSD,
        val cipher: String = DEFAULT_CIPHER,
        val docId: String  = DEFAULT_DOC_ID
    )

    private val tokenLock = Mutex()
    @Volatile private var liveTokens    = LiveTokens()
    @Volatile private var lastRefreshAt = 0L

    // In-memory CookieJar — datr auto-save হবে
    private val cookieStore = ConcurrentHashMap<String, Cookie>()
    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) cookieStore[c.name] = c
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            cookieStore.values.filter { it.matches(url) }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .cookieJar(cookieJar)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    val cachedResults = ConcurrentHashMap<String, PhoneItem>()

    // ═══════════════════════════════════════════════════════════
    //  PARSER
    // ═══════════════════════════════════════════════════════════
    fun parseNumbers(rawInput: String): List<String> {
        val seen = mutableSetOf<String>()
        val out  = mutableListOf<String>()
        val m = Pattern.compile("\\d+").matcher(rawInput)
        while (m.find()) {
            val d = m.group()
            if (d.length >= 7 && seen.add(d)) out.add(d)
        }
        return out.take(10)
    }

    // ═══════════════════════════════════════════════════════════
    //  LIVE TOKEN FETCH — Python fetch_live_tokens() এর পোর্ট
    // ═══════════════════════════════════════════════════════════
    private suspend fun fetchLiveTokens(force: Boolean = false): Boolean = tokenLock.withLock {
        val now = System.currentTimeMillis()
        if (!force && (now - lastRefreshAt) < 30_000L) return@withLock false

        return@withLock try {
            val req = Request.Builder()
                .url(IDENTIFY_URL)
                .get()
                .addHeader("User-Agent", UA)
                .addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .addHeader("Accept-Language", "en-US,en;q=0.9")
                .build()

            val resp = client.newCall(req).execute()
            if (!resp.isSuccessful) return@withLock false
            val html = resp.body?.string() ?: return@withLock false

            val lsd = Regex("\"LSD\",\\[\\],\\{\"token\":\"([^\"]+)\"")
                .find(html)?.groupValues?.get(1)

            val cipher = Regex("\"cipher_text\"\\s*:\\s*\"([^\"]+)\"")
                .find(html)?.groupValues?.get(1)
                ?: Regex("cipher_text\\s*:\\s*['\"]([^'\"]+)['\"]")
                    .find(html)?.groupValues?.get(1)

            val docId = Regex("\"doc_id\"\\s*:\\s*\"(\\d+)\"")
                .find(html)?.groupValues?.get(1)
                ?: Regex("\"docID\"\\s*:\\s*\"(\\d+)\"")
                    .find(html)?.groupValues?.get(1)
                ?: Regex("\"doc_id\"\\s*:\\s*(\\d+)")
                    .find(html)?.groupValues?.get(1)

            liveTokens = LiveTokens(
                lsd    = lsd    ?: liveTokens.lsd,
                cipher = cipher ?: liveTokens.cipher,
                docId  = docId  ?: liveTokens.docId
            )
            lastRefreshAt = System.currentTimeMillis()
            true
        } catch (_: Exception) {
            false
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  PAYLOAD / HEADERS
    // ═══════════════════════════════════════════════════════════
    private fun computeJazoest(lsd: String): String {
        var sum = 0
        for (ch in lsd) sum += ch.code
        return "2$sum"
    }

    private fun buildHeaders(lsd: String): List<Pair<String, String>> = listOf(
        "User-Agent"                  to UA,
        "Accept-Encoding"             to "gzip, deflate",
        "Content-Type"                to "application/x-www-form-urlencoded",
        "sec-ch-ua-full-version-list" to "\"Chromium\";v=\"155.0.8059.43\", \"Not(A:Brand\";v=\"24.0.0.0\"",
        "sec-ch-ua-platform"          to "\"Windows\"",
        "x-fb-navigation-chain"       to "CAAFBAccountSearchRoot.react,comet.caa.account_recovery.account_search,via_cold_start,1792144816098,553013,,,",
        "sec-ch-ua"                   to "\"Chromium\";v=\"155\", \"Not(A:Brand\";v=\"24\"",
        "x-fb-friendly-name"          to "CAAFBAccountSearchViewQuery",
        "sec-ch-ua-mobile"            to "?0",
        "sec-ch-ua-model"             to "\"itel S665L\"",
        "x-asbd-id"                   to "359341",
        "x-fb-lsd"                    to lsd,
        "sec-ch-prefers-color-scheme" to "light",
        "sec-ch-ua-platform-version"  to "\"12.0.0\"",
        "origin"                      to "https://www.facebook.com",
        "x-requested-with"            to "mark.via.gp",
        "sec-fetch-site"              to "same-origin",
        "sec-fetch-mode"              to "cors",
        "sec-fetch-dest"              to "empty",
        "referer"                     to "https://www.facebook.com/login/identify/",
        "accept-language"             to "en-US,en;q=0.9,my-MM;q=0.8,my;q=0.7,fr-FR;q=0.6,fr;q=0.5",
        "priority"                    to "u=1, i"
    )

    private fun buildPayload(phone: String, t: LiveTokens): FormBody {
        val variables = JSONObject().apply {
            put("params", JSONObject().apply {
                put("cipher_text",      t.cipher)
                put("context",          "recover")
                put("event_request_id", UUID.randomUUID().toString())
                put("friend_name",      "")
                put("search_query",     phone)
                put("waterfall_id",     UUID.randomUUID().toString())
            })
        }
        val spinT = (System.currentTimeMillis() / 1000L).toString()

        return FormBody.Builder()
            .add("av", "0").add("__aaid", "0").add("__user", "0")
            .add("__a", "1").add("__req", "5")
            .add("__hs", "20742.HYP:comet_loggedout_pkg.2.1...0")
            .add("dpr", "2").add("__ccg", "EXCELLENT")
            .add("__rev", "1050579926")
            .add("__s", "o3r701:e35cp2:a8v994")
            .add("__hsi", "7697203363611462860")
            .add("__dyn", "7xe6E5q5U5ObwKBAg5S1Dxu13w8CewSwMwNw9G2S0im3y4o0B-q1ew6ywaq0yE6ucw5Mx62G3i1ywOwv89k2C1Fwc60D85m1mzXwae4UaEW0LobrwmE2eUlwhE2FBwxw4BwqEGdwtU2ewbS1LwTwKG2-0VE6O1FwgWzU6PhA6bwlV4A2K7E5y0_8464o1oE0ye3mdw9-")
            .add("__csr", "gGR8qxcyAV1W4Ebv7OkytOluZ25Vp48CB9z8x4Qp194pAmF_GXqbH8V6VmF48lprALCJaXCaByi9pAF9d4JUORpFtxm4uA1bwPVU46vyUN4yem3yy12m2h1quFUK4UaLwFxa2y0IpoqxS581mEc8CA08Qguw44xG6Q0cUwWw9u78ekx0O217wm83wwYw7uw0h_uteQu0su07j80ZS0bCDgixihw0MxAw34E0LOi04y8013wFzw0jD202Oo09D60oqbw0F7w0ilF807q-ii19w61wewU8U0r3wywbVw1QOa85oO")
            .add("__hsdp", "gebY6HgNAH1211wa26C22K8c0rZe0JA9wywx80X80we08Iw8i09Ew0BDw2D81wo")
            .add("__hblp", "0dS0jS0Ao1ckU31wgp83JwfK360PVo2-wdu0Bonwr814Eqwg83Vw1460nS0vW0o62q0QU1O81wobUG2q1axe0vK0Fo6m0oS4U2Bw")
            .add("__sjsp", "gebYuwD4onpaMgwgo2Xo1-82SgC2a24w")
            .add("__comet_req", "15")
            .add("lsd",      t.lsd)
            .add("jazoest",  computeJazoest(t.lsd))
            .add("__spin_r", "1050579926")
            .add("__spin_b", "trunk")
            .add("__spin_t", spinT)
            .add("__crn",    "comet.fbweb.CometCAAAccountSearchRoute")
            .add("qpl_active_flow_ids", "516759801")
            .add("fb_api_caller_class", "RelayModern")
            .add("fb_api_req_friendly_name", "CAAFBAccountSearchViewQuery")
            .add("server_timestamps", "true")
            .add("variables", variables.toString())
            .add("doc_id",    t.docId)
            .add("fb_api_analytics_tags", "[\"qpl_active_flow_ids=516759801\"]")
            .build()
    }

    // ═══════════════════════════════════════════════════════════
    //  RESULT
    // ═══════════════════════════════════════════════════════════
    data class CheckResult(
        val status: String,
        val tagType: PhoneItem.TagType,
        val description: String
    )

    // ═══════════════════════════════════════════════════════════
    //  CORE CHECK — Python v2 classification হুবহু
    // ═══════════════════════════════════════════════════════════
    private suspend fun checkNumberInternal(phone: String): CheckResult = withContext(Dispatchers.IO) {
        val tokens    = liveTokens
        val formatted = if (phone.startsWith("+")) phone else "+$phone"

        try {
            val builder = Request.Builder()
                .url(GRAPHQL_URL)
                .post(buildPayload(formatted, tokens))
            for ((k, v) in buildHeaders(tokens.lsd)) builder.addHeader(k, v)

            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful)
                    return@withContext CheckResult("error", PhoneItem.TagType.ERROR, "HTTP ${resp.code}")

                val body = resp.body?.string()
                    ?: return@withContext CheckResult("error", PhoneItem.TagType.ERROR, "Empty response")

                val json = try { JSONObject(body) } catch (_: Exception) {
                    return@withContext CheckResult("error", PhoneItem.TagType.ERROR, "Bad JSON: ${body.take(60)}")
                }

                // Top-level GraphQL errors
                val gerrs = json.optJSONArray("errors")
                if (gerrs != null && gerrs.length() > 0) {
                    val parts = (0 until gerrs.length()).map { i ->
                        val e = gerrs.optJSONObject(i)
                        if (e != null) "[${e.optString("code", "?")}] ${e.optString("message", "")}"
                        else gerrs.optString(i)
                    }
                    val msg = parts.joinToString(" | ")
                    val low = msg.lowercase()
                    val isAuth = listOf(
                        "logged in", "log in", "login", "session", "checkpoint",
                        "consent", "invalid token", "expired", "auth"
                    ).any { it in low }
                    return@withContext if (isAuth)
                        CheckResult("auth", PhoneItem.TagType.AUTH, msg.take(150))
                    else
                        CheckResult("error", PhoneItem.TagType.ERROR, "gql: ${msg.take(140)}")
                }

                // Normal data
                val search = json.optJSONObject("data")
                    ?.optJSONObject("caa_ar_fb_account_search")
                    ?: return@withContext CheckResult(
                        "unknown", PhoneItem.TagType.UNKNOWN, "empty graphql data"
                    )

                val accounts = search.optJSONArray("accounts")
                val desc = search.optJSONObject("error_content")
                    ?.optString("description", "")?.trim() ?: ""

                if ((accounts?.length() ?: 0) > 0) {
                    return@withContext CheckResult(
                        "taken", PhoneItem.TagType.TAKEN,
                        "${accounts!!.length()} account(s)"
                    )
                }

                val dlow = desc.lowercase()
                if ("no account found" in dlow || "no results" in dlow ||
                    "couldn't find" in dlow  || "could not find" in dlow) {
                    return@withContext CheckResult(
                        "free", PhoneItem.TagType.FRESH,
                        desc.ifEmpty { "No account found" }
                    )
                }

                // Python v2 fix: desc থাকলেও TAKEN নয় → UNKNOWN
                if (desc.isNotEmpty()) {
                    return@withContext CheckResult(
                        "unknown", PhoneItem.TagType.UNKNOWN, desc.take(120)
                    )
                }

                CheckResult("unknown", PhoneItem.TagType.UNKNOWN, "empty result")
            }
        } catch (e: Exception) {
            CheckResult("error", PhoneItem.TagType.ERROR, "net: ${e.message?.take(100) ?: "unknown"}")
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  AUTH-AWARE RETRY (Python process_one এর মতো)
    // ═══════════════════════════════════════════════════════════
    private suspend fun checkWithRetry(phone: String): CheckResult {
        var result      = checkNumberInternal(phone)
        var authRetried = false
        var attempts    = 0
        while (true) {
            attempts++
            if (result.status == "auth" && !authRetried) {
                fetchLiveTokens(force = false)
                authRetried = true
                result = checkNumberInternal(phone)
                continue
            }
            if (result.status in listOf("free", "taken", "unknown", "auth")) break
            if (attempts > 1) break
            delay(1_500L)
            result = checkNumberInternal(phone)
        }
        return result
    }

    private fun mapTag(r: CheckResult): Pair<String, PhoneItem.TagType> = when (r.tagType) {
        PhoneItem.TagType.FRESH   -> "Fresh (Free)" to PhoneItem.TagType.FRESH
        PhoneItem.TagType.TAKEN   -> "Taken (Used)" to PhoneItem.TagType.TAKEN
        PhoneItem.TagType.UNKNOWN -> "Unknown"      to PhoneItem.TagType.UNKNOWN
        PhoneItem.TagType.AUTH    -> "Auth Error"   to PhoneItem.TagType.AUTH
        else                      -> "Error"        to PhoneItem.TagType.ERROR
    }

    // ═══════════════════════════════════════════════════════════
    //  PUBLIC APIs
    // ═══════════════════════════════════════════════════════════

    /** Splash/Init-এ একবার কল করুন। */
    suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        fetchLiveTokens(force = true)
    }

    suspend fun checkNumberTag(phone: String): Pair<String, PhoneItem.TagType> =
        withContext(Dispatchers.IO) {
            val formatted = if (phone.startsWith("+")) phone else "+$phone"
            val result = checkWithRetry(formatted)
            val pair   = mapTag(result)
            val clean  = phone.replace("[^0-9]".toRegex(), "")
            cachedResults[clean] = PhoneItem(formatted, pair.first, pair.second, result.description)
            pair
        }

    suspend fun processVirtualNumbers(
        rawNumbersInput: String,
        onProgress: (Int, Int, PhoneItem) -> Unit,
        onFinished: (List<PhoneItem>) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (lastRefreshAt == 0L) fetchLiveTokens(force = true)

        val numbers = parseNumbers(rawNumbersInput)
        val checked = mutableListOf<PhoneItem>()
        val total   = numbers.size

        for ((i, num) in numbers.withIndex()) {
            val formatted = if (num.startsWith("+")) num else "+$num"
            val result    = checkWithRetry(formatted)
            val (statusText, tagType) = mapTag(result)

            val item  = PhoneItem(formatted, statusText, tagType, result.description)
            val clean = num.replace("[^0-9]".toRegex(), "")
            cachedResults[clean] = item
            checked.add(item)

            withContext(Dispatchers.Main) { onProgress(i + 1, total, item) }
            if (i < total - 1) delay(400L)
        }

        withContext(Dispatchers.Main) { onFinished(checked) }
    }

    // ── Legacy blocking (background thread থেকে কল করুন) ──
    @Deprecated("Use checkNumberTag (suspend)")
    fun checkSingleNumberDirect(phone: String): CheckResult =
        runBlocking { checkNumberInternal(phone) }

    @Deprecated("Use checkNumberTag (suspend)")
    fun checkSingleNumber(phone: String): String = when (checkSingleNumberDirect(phone).tagType) {
        PhoneItem.TagType.FRESH   -> "fresh"
        PhoneItem.TagType.TAKEN   -> "taken"
        PhoneItem.TagType.UNKNOWN -> "unknown"
        else                      -> "error"
    }
}
