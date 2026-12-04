package io.github.project.vault.core.cloud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import io.github.project.vault.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object OAuthManager {
    private const val TAG = "OAuthManager"

    // Supplied at build time: local.properties -> BuildConfig. Never inline these.
    val CLIENT_ID: String = BuildConfig.GOOGLE_OAUTH_CLIENT_ID
    val CLIENT_SECRET: String = BuildConfig.GOOGLE_OAUTH_CLIENT_SECRET

    // Rejects the placeholder values shipped in local.properties.example. A bare
    // isNotBlank() check passes "<paste your client id here>", which then fails against
    // Google with a confusing error instead of the clear "not configured" message.
    val isConfigured: Boolean
        get() = looksReal(CLIENT_ID) && looksReal(CLIENT_SECRET)

    private fun looksReal(value: String): Boolean {
        if (value.isBlank()) return false
        if (value.contains("<") || value.contains(">")) return false
        val lowered = value.lowercase()
        if (lowered.contains("your-") || lowered.contains("paste ") || lowered.contains("xxxx")) return false
        return true
    }

    const val LOOPBACK_PORT = 53682
    const val REDIRECT_URI = "http://127.0.0.1:$LOOPBACK_PORT"

    const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    const val SCOPE_DRIVE_APPDATA = "https://www.googleapis.com/auth/drive.appdata"
    private const val SCOPES = "$SCOPE_DRIVE_FILE $SCOPE_DRIVE_APPDATA email profile"

    private const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val USER_INFO_URL = "https://www.googleapis.com/oauth2/v2/userinfo"
    private const val PREF_KEY_VERIFIER = "pkce_code_verifier"
    private const val PREF_KEY_STATE = "oauth_state"

    private const val PREF_FILE = "vault_oauth_prefs"

    private val httpClient = OkHttpClient()
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Incremented on every new sign-in attempt so a stale receiver from a previous
    // attempt can never complete the current flow.
    private val generation = AtomicInteger(0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var pendingCallback: ((Boolean, String?) -> Unit)? = null

    private val concluded = AtomicBoolean(true)

    fun startBrowserAuth(context: Context, onAuthComplete: (Boolean, String?) -> Unit) {
        if (!isConfigured) {
            Log.e(TAG, "Google Drive OAuth client ID/secret missing from BuildConfig")
            onAuthComplete(
                false,
                "This build has no Google OAuth credentials configured (google.oauth.client.id / google.oauth.client.secret in local.properties)"
            )
            return
        }

        // 1. Generate PKCE verifier + CSRF state
        val codeVerifier = generateCodeVerifier()
        val codeChallenge = generateCodeChallenge(codeVerifier)
        val state = generateCodeVerifier()

        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(PREF_KEY_VERIFIER, codeVerifier)
            .putString(PREF_KEY_STATE, state)
            .apply()

        // 2. Bind the receiver BEFORE opening the browser. Previously this ran inside a
        //    coroutine that raced the launch, so a fast redirect could hit a dead port.
        if (!startLoopbackServer(context, onAuthComplete)) {
            onAuthComplete(false, "Could not start sign-in receiver on port $LOOPBACK_PORT (already in use)")
            return
        }

        // 3. Build Authorization URL
        val authUri = Uri.parse(AUTH_URL).buildUpon()
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent select_account")
            .build()

        // 4. Open in Chrome Custom Tabs or default browser
        try {
            val customTabsIntent = CustomTabsIntent.Builder().build()
            customTabsIntent.launchUrl(context, authUri)
        } catch (e: Exception) {
            Log.w(TAG, "Custom Tabs unavailable, falling back to browser intent", e)
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, authUri).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(browserIntent)
            } catch (inner: Exception) {
                Log.e(TAG, "No browser available to complete sign-in", inner)
                startLoopbackServerCleanup()
                onAuthComplete(false, "No browser available to complete sign-in")
            }
        }
    }

    /**
     * Binds the loopback receiver synchronously and starts accepting on every incoming
     * connection. Returns false if the port could not be bound.
     */
    private fun startLoopbackServer(context: Context, onAuthComplete: (Boolean, String?) -> Unit): Boolean {
        val gen = generation.incrementAndGet()
        startLoopbackServerCleanup()

        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                // Bind to loopback only. The previous `ServerSocket(port)` listened on
                // 0.0.0.0, exposing the authorization code to the local network.
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), LOOPBACK_PORT))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind OAuth receiver on 127.0.0.1:$LOOPBACK_PORT", e)
            return false
        }

        serverSocket = socket
        pendingCallback = onAuthComplete
        concluded.set(false)

        serverScope.launch {
            try {
                // Loop, not a single accept(). Custom Tabs opens speculative connections
                // and favicon probes; those must not consume the only slot.
                while (generation.get() == gen && !socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (e: Exception) {
                        break
                    }
                    try {
                        handleConnection(context, client, gen)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error handling OAuth redirect", e)
                        runCatching { client.close() }
                    }
                }
            } finally {
                runCatching { socket.close() }
                if (serverSocket === socket) serverSocket = null
            }
        }
        return true
    }

    private suspend fun handleConnection(context: Context, client: Socket, gen: Int) {
        val requestLine = try {
            client.getInputStream().bufferedReader().readLine().orEmpty()
        } catch (e: Exception) {
            ""
        }

        val target = requestLine.split(" ").getOrNull(1).orEmpty()
        if (target.isBlank()) {
            runCatching { client.close() }
            return
        }

        val uri = Uri.parse(if (target.startsWith("http")) target else "http://127.0.0.1$target")
        val code = uri.getQueryParameter("code")
        val error = uri.getQueryParameter("error")
        val returnedState = uri.getQueryParameter("state")

        // Anything that is not an authorization response (favicon, pre-connect, stray
        // request) must leave the receiver armed and listening.
        if (code.isNullOrBlank() && error.isNullOrBlank()) {
            respond(client, 404, simplePage("Not found", "This endpoint only completes FrostBackup sign-in."))
            return
        }

        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val expectedState = prefs.getString(PREF_KEY_STATE, null)

        if (expectedState != null && returnedState != expectedState) {
            Log.w(TAG, "OAuth state mismatch: expected=$expectedState returned=$returnedState")
            respond(client, 400, simplePage(
                "Sign-in rejected",
                "The authorization response did not match this sign-in request. Please start the sign-in again from FrostBackup."
            ))
            finish(gen, false, "Sign-in failed: state mismatch")
            return
        }

        if (!error.isNullOrBlank()) {
            Log.w(TAG, "Authorization returned error: $error")
            respond(client, 400, simplePage("Authorization denied", "Google returned: $error"))
            finish(gen, false, "Sign-in failed: $error")
            return
        }

        respond(client, 200, successPage())

        val success = exchangeCodeForToken(context, code!!)
        if (success) {
            prefs.edit().remove(PREF_KEY_STATE).apply()
            finish(gen, true, "Connected to Google Drive!")
        } else {
            finish(gen, false, "Failed to verify token")
        }
    }

    private suspend fun finish(gen: Int, success: Boolean, message: String?) {
        if (!concluded.compareAndSet(false, true)) return
        if (generation.get() != gen) return

        generation.incrementAndGet()
        startLoopbackServerCleanup()

        val callback = pendingCallback
        pendingCallback = null
        withContext(Dispatchers.Main) {
            callback?.invoke(success, message)
        }
    }

    private fun startLoopbackServerCleanup() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun respond(client: Socket, status: Int, html: String) {
        try {
            val bytes = html.toByteArray(Charsets.UTF_8)
            val reason = if (status == 200) "OK" else "Bad Request"
            val header = "HTTP/1.1 $status $reason\r\n" +
                    "Content-Type: text/html; charset=UTF-8\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(header.toByteArray(Charsets.UTF_8))
                write(bytes)
                flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing OAuth response", e)
        } finally {
            runCatching { client.close() }
        }
    }

    private fun shell(title: String, accent: String, body: String): String = """
        <!DOCTYPE html>
        <html>
        <head><meta name="viewport" content="width=device-width, initial-scale=1"></head>
        <body style="font-family:system-ui,sans-serif; text-align:center; padding-top:60px; background:#121212; color:#fff;">
            <h2 style="color:$accent; font-size:26px;">$title</h2>
            $body
        </body>
        </html>
    """.trimIndent()

    private fun successPage(): String = shell(
        "✓ Connected to FrostBackup!",
        "#00e676",
        """
            <p style="color:#bbb; font-size:16px;">Google Drive authorization was successful.</p>
            <p style="color:#888; font-size:14px;">You can now close this tab and return to FrostBackup.</p>
        """.trimIndent()
    )

    private fun simplePage(title: String, message: String): String = shell(
        title,
        "#ff5252",
        """<p style="color:#bbb; font-size:16px;">${message.replace("<", "&lt;")}</p>"""
    )

    suspend fun handleAuthCode(context: Context, code: String): Boolean = exchangeCodeForToken(context, code)

    private suspend fun exchangeCodeForToken(context: Context, code: String): Boolean = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val codeVerifier = prefs.getString(PREF_KEY_VERIFIER, null) ?: run {
            Log.e(TAG, "Token exchange aborted: PKCE verifier missing (flow restarted?)")
            return@withContext false
        }

        try {
            val formBody = FormBody.Builder()
                .add("client_id", CLIENT_ID)
                .add("client_secret", CLIENT_SECRET)
                .add("code", code)
                .add("code_verifier", codeVerifier)
                .add("grant_type", "authorization_code")
                .add("redirect_uri", REDIRECT_URI)
                .build()

            val tokenRequest = Request.Builder()
                .url(TOKEN_URL)
                .post(formBody)
                .build()

            val response = httpClient.newCall(tokenRequest).execute()
            if (!response.isSuccessful) {
                Log.e(TAG, "Token exchange failed: HTTP ${response.code} ${response.body?.string()}")
                return@withContext false
            }

            val jsonResponse = JSONObject(response.body?.string() ?: "")
            val accessToken = jsonResponse.getString("access_token")
            val refreshToken = jsonResponse.optString("refresh_token", null)

            val profileRequest = Request.Builder()
                .url(USER_INFO_URL)
                .header("Authorization", "Bearer $accessToken")
                .build()

            val profileResponse = httpClient.newCall(profileRequest).execute()
            var email = "Google User"
            var displayName = "Google User"
            if (profileResponse.isSuccessful) {
                val profileJson = JSONObject(profileResponse.body?.string() ?: "")
                email = profileJson.optString("email", email)
                displayName = profileJson.optString("name", displayName)
            } else {
                Log.w(TAG, "Profile lookup failed: HTTP ${profileResponse.code}")
            }

            val driveManager = GoogleDriveManager(context)
            driveManager.saveAccount(email, displayName, accessToken, refreshToken)
            GoogleDriveManager.invalidateCache()
            prefs.edit().remove(PREF_KEY_VERIFIER).apply()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Exception exchanging authorization code", e)
            false
        }
    }

    private fun generateCodeVerifier(): String {
        val secureRandom = SecureRandom()
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val bytes = verifier.toByteArray(Charsets.US_ASCII)
        val messageDigest = MessageDigest.getInstance("SHA-256")
        messageDigest.update(bytes)
        val digest = messageDigest.digest()
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
}
