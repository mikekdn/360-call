package app.x6call

import android.Manifest
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.content.res.ColorStateList
import android.graphics.Color
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.arashivision.sdk.camera.api.CameraDevice
import com.arashivision.sdk.camera.api.param.listener.DisconnectListener
import com.arashivision.sdk.camera.api.preview.CameraStreamListener
import com.arashivision.sdk.camera.api.preview.PreviewStreamParamsUpdate
import com.arashivision.sdk.camera.core.model.ConnectType
import com.arashivision.sdk.camera.core.model.option.SensorMode
import com.arashivision.sdk.common.exception.InstaException
import com.arashivision.sdk.media.api.common.RenderModel
import com.arashivision.sdk.media.api.listener.PlayerViewListener
import com.arashivision.sdk.media.api.params.PreviewParams
import com.arashivision.sdk.media.core.model.WindowCropInfo
import com.arashivision.sdk.media.player.preview.InstaCapturePlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Sender side of the 360 call.
 *
 * Camera (USB, "Android" mode) -> Insta360 SDK preview stream -> the SDK stitches both lenses and
 * draws the flat 360 picture onto a Surface owned by [WhipPublisher] -> WebRTC to the media server
 * -> viewers watch it over WebRTC.
 *
 * The SDK's own RTMP live push is not used: it needs a "live" capture mode, which the X6 lacks.
 *
 * Order matters to the SDK and follows Insta360's demo:
 *   connect -> preview.init/startStream -> player prepare/play -> bind the player's pipeline.
 * Teardown runs in reverse.
 */
class MainActivity : AppCompatActivity() {

    private enum class Phase { DISCONNECTED, CONNECTING, STARTING_PREVIEW, READY, STARTING_CALL, IN_CALL }

    private data class Resolution(val width: Int, val height: Int, val mbps: Int) {
        override fun toString() = "$width×$height"
    }

    // A flat 360 picture is always twice as wide as it is tall.
    private val resolutions = listOf(
        Resolution(1440, 720, 4),
        Resolution(1920, 960, 6),
        Resolution(2560, 1280, 8),
        Resolution(3840, 1920, 12),
    )

    private lateinit var previewContainer: FrameLayout
    private lateinit var previewPlaceholder: TextView
    private lateinit var serverInput: EditText
    private lateinit var roomInput: EditText
    private lateinit var resolutionSpinner: Spinner
    private lateinit var callButton: ImageButton
    private lateinit var muteButton: ImageButton
    private lateinit var videoButton: ImageButton
    private lateinit var settingsButton: ImageButton
    private lateinit var shareButton: ImageButton
    private lateinit var lockButton: ImageButton
    /** True while the touch that closed the chat is still down, so that it does nothing more. */
    private var closingChatTouch = false

    /** Opens the phone's share sheet with the link that takes a friend straight into this room. */
    private fun shareRoomLink() {
        val (server, room) = readServerAndRoom() ?: return
        lifecycleScope.launch {
            // The link carries the room's link key, fetched now; never the call password.
            val key = withContext(Dispatchers.IO) { CallAddress.linkKey(server, room) }
            if (key.isEmpty() && CallAddress.isPublic(server)) {
                render("Could not get the room's link from $server. Check the connection and the call password.")
                return@launch
            }
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, CallAddress.link(server, room, key))
            startActivity(Intent.createChooser(send, getString(R.string.share_link)))
        }
    }
    private lateinit var setupPanel: View
    private lateinit var selfFeed: FeedView
    /** One per other person who can be in the call; shown while that person shares a camera. */
    private lateinit var remoteFeeds: List<FeedView>
    /** One per other person too: shown in place of their feed while they are there with sound only. */
    private lateinit var remoteAvatars: List<TextView>

    // region notifications

    private lateinit var notifySwitch: android.widget.Switch

    /** Shows whether the room in the settings is muted, without that counting as a change. */
    private fun syncNotifySwitch() {
        val on = !RoomWatchService.isMuted(this, roomInput.text.toString().trim())
        if (notifySwitch.isChecked != on) {
            notifySwitch.setOnCheckedChangeListener(null)
            notifySwitch.isChecked = on
            notifySwitch.setOnCheckedChangeListener { _, checked ->
                RoomWatchService.setMuted(this, roomInput.text.toString().trim(), !checked)
                if (checked) askToNotify()
                RoomWatchService.start(this)
            }
        }
    }

    /** From Android 13 the user has to allow notifications; Android asks them, at most twice. */
    private fun askToNotify() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 71)
        }
    }

    // endregion

    // region updates

    /** Asks the server a question about the room's chat address and gives back the answer, or null. */
    private suspend fun askServer(server: String, room: String, question: String): org.json.JSONObject? =
        withContext(Dispatchers.IO) {
            runCatching {
                val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?$question")
                    .openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                CallKey.sign(connection)
                try {
                    org.json.JSONObject(connection.inputStream.bufferedReader().readText())
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

    /**
     * When the app is opened: if the server offers a newer build than this one, asks whether to
     * update. Saying yes opens the download in the phone's browser; Android then installs it
     * over this one when the downloaded file is opened.
     */
    private suspend fun offerUpdate() {
        // Opening the app shows the start screen (the room's chat and the two green buttons); the
        // user joins the call from there.
        updateOffered()
    }

    // endregion

    // region the list of rooms
    //
    // The back button on a room's start screen leads here: the rooms joined before (kept on this
    // phone with their passwords, newest first) and a form to join another. The settings button
    // sits at this page's top left.

    private lateinit var backButton: ImageButton
    private lateinit var roomsPanel: View
    private var roomsShowing = false
    private var chatJob: kotlinx.coroutines.Job? = null

    private class SavedRoom(val name: String, val password: String)

    private fun savedRooms(): List<SavedRoom> = runCatching {
        val list = org.json.JSONArray(prefs.getString("rooms", "[]"))
        List(list.length()) { index ->
            val room = list.getJSONObject(index)
            SavedRoom(room.getString("name"), room.optString("password"))
        }
    }.getOrDefault(emptyList())

    private fun saveRooms(rooms: List<SavedRoom>) {
        val list = org.json.JSONArray()
        rooms.forEach { list.put(org.json.JSONObject().put("name", it.name).put("password", it.password)) }
        prefs.edit().putString("rooms", list.toString()).apply()
    }

    private fun rememberRoom(name: String, password: String) =
        saveRooms(listOf(SavedRoom(name, password)) + savedRooms().filter { it.name != name })

    /** Follows the chat of the room in the settings; called again when the room changes. */
    private fun startChat() {
        chatJob?.cancel()
        chatJob = lifecycleScope.launch { chat.follow(onEdits = { onChatEdits(it) }, onMore = { olderChatLeft = it }, onState = { onChatState(it) }) { messages, fresh -> onChatMessages(messages, fresh) } }
    }

    /** Makes [room] the room this phone is in, and shows its start screen. */
    private fun enterRoom(room: SavedRoom) {
        roomInput.setText(room.name)
        // (Setting the password field also makes it the password sent with every request.)
        findViewById<EditText>(R.id.passwordInput).setText(room.password)
        prefs.edit().putString("room", room.name)
            .putStringSet("gone_rooms", prefs.getStringSet("gone_rooms", emptySet()).orEmpty() - room.name).apply()
        rememberRoom(room.name, room.password)
        showRooms(false)
        refreshLikeButton()
        startChat()
        syncNotifySwitch()
        RoomWatchService.start(this)
        render("") // the room's name is already on the button beside the back arrow
    }

    private fun showRooms(show: Boolean) {
        if (show && !outsideCall()) return
        roomsShowing = show
        roomsPanel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            showSetup(false)
            fillRooms()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(roomsPanel.windowToken, 0)
            val root = roomsPanel.parent as android.view.ViewGroup
            listOf(roomsPanel, addRoomButton, settingsButton).forEach { root.bringChildToFront(it) }
            checkServerNetwork()
        } else {
            showSetup(false)
        }
        controlBar.visibility = if (show || floating) View.GONE else View.VISIBLE
        backToRooms.isEnabled = !show && outsideCall()
        showTopRow()
    }

    /** The phone's own back button does the same as the arrow on a room's start screen. */
    private val backToRooms = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showRooms(true)
    }

    private var joinCard: View? = null
    private var joinGoogle: View? = null

    /** The card at the top of the page while nobody is signed in: join a room, or sign in or register. */
    private fun makeJoinCard(): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val fill = android.widget.LinearLayout.LayoutParams.MATCH_PARENT
        val wrap = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        val text = android.text.InputType.TYPE_CLASS_TEXT
        val keyboard = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        val nameField = dialogField(getString(R.string.room_hint), text or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS, 60)
        val passwordField = dialogField(getString(R.string.rooms_password_hint), text or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
        listOf(nameField, passwordField).forEach { field -> field.setOnClickListener { keyboard.showSoftInput(field, 0) } }
        val error = TextView(this).apply { setTextColor(Color.rgb(0xFF, 0x9C, 0x94)); visibility = View.GONE }
        fun say(problem: String) { error.text = problem; error.visibility = if (problem.isEmpty()) View.GONE else View.VISIBLE }
        fun pill(label: String, main: Boolean, onPress: () -> Unit) = android.widget.Button(this).apply {
            this.text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 16f
            setBackgroundResource(if (main) R.drawable.pill_red else R.drawable.pill_input)
            if (main) backgroundTintList = ColorStateList.valueOf(COLOR_START_CALL)
            stateListAnimator = null
            setOnClickListener { onPress() }
        }
        val join = pill(getString(R.string.rooms_join), true) {
            joinTypedRoom(false, nameField.text.toString().trim(), passwordField.text.toString().trim(), say = { say(it) }, done = {
                nameField.setText(""); passwordField.setText(""); say("")
                keyboard.hideSoftInputFromWindow(nameField.windowToken, 0)
            })
        }
        val pair = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            addView(pill("Sign in", false) { askSignIn() }, android.widget.LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
            addView(pill("Register", false) { askRegister() }, android.widget.LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        val google = pill("Sign in with Google", false) { googleSignIn() }.also { joinGoogle = it }
        return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.settings_panel)
            setPadding(dp(18), dp(18), dp(18), dp(16))
            layoutParams = android.widget.LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(16) }
            addView(TextView(this@MainActivity).apply {
                this.text = getString(R.string.rooms_join_title)
                setTextColor(Color.WHITE)
                textSize = 20f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, android.widget.LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(12) })
            addView(nameField)
            addView(passwordField)
            addView(error, android.widget.LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(8) })
            addView(join, android.widget.LinearLayout.LayoutParams(fill, dp(48)))
            addView(TextView(this@MainActivity).apply {
                this.text = "or, with an account"
                setTextColor(Color.argb(0xB0, 0xFF, 0xFF, 0xFF))
                textSize = 13f
                gravity = Gravity.CENTER
            }, android.widget.LinearLayout.LayoutParams(fill, wrap).apply { topMargin = dp(12); bottomMargin = dp(8) })
            addView(pair, android.widget.LinearLayout.LayoutParams(fill, wrap))
            addView(google, android.widget.LinearLayout.LayoutParams(fill, dp(48)).apply { topMargin = dp(8) })
        }
    }

    private fun fillRooms() {
        val list = findViewById<android.widget.LinearLayout>(R.id.roomsList)
        val density = resources.displayMetrics.density
        val current = roomInput.text.toString().trim()
        // With nobody signed in, the page leads with joining a room, signing in and registering
        // (the card stays put while the rows under it are redrawn, so typing is not lost).
        val signedOut = accountKey().isEmpty()
        for (index in list.childCount - 1 downTo 0) if (list.getChildAt(index) !== joinCard || !signedOut) list.removeViewAt(index)
        if (signedOut) {
            val card = joinCard ?: makeJoinCard().also { joinCard = it }
            if (card.parent == null) list.addView(card, 0)
        } else joinCard = null
        val mine = savedRooms()
        for (room in mine + serverRooms.filter { found -> mine.none { it.name == found.name } }) {
            val listed = mine.any { it.name == room.name }
            val row = TextView(this).apply {
                // A tick marks the room this phone is in; a crossed bell, one whose notifications are off.
                text = roomTitleOf(room.name) + (if (room.name == current) "   ✓" else "") +
                    (if (RoomWatchService.isMuted(this@MainActivity, room.name)) "   🔕" else "")
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.pill_input)
                setPadding((20 * density).toInt(), 0, (20 * density).toInt(), 0)
                setOnClickListener { enterRoom(room) }
                // Under the name, the room's newest message; after it, how many are unread here.
                val title = text
                val server = serverInput.text.toString().trim()
                if (server.matches(Regex("[A-Za-z0-9.-]+"))) lifecycleScope.launch {
                    val peek = ChatFiles.peek(
                        "${CallAddress.site(server)}/chat/${room.name}", room.password,
                        prefs.getLong("read_" + room.name, 0L), Device.by(this@MainActivity),
                    ) ?: return@launch
                    // The room was renamed since this phone last looked: the list is drawn again.
                    if (peek.title.isNotBlank() && peek.title != roomTitleOf(room.name)) {
                        setRoomTitle(room.name, peek.title)
                        if (room.name == current) showWhoHere()
                        return@launch fillRooms()
                    }
                    if (peek.last.isEmpty()) return@launch
                    text = android.text.SpannableStringBuilder(title).apply {
                        if (peek.unread > 0 && room.name != current) {
                            val from = length
                            append("   ${if (peek.unread > 99) "99+" else peek.unread.toString()} new")
                            setSpan(android.text.style.ForegroundColorSpan(Color.rgb(0x5B, 0xA8, 0xFF)), from, length, 0)
                            setSpan(android.text.style.RelativeSizeSpan(0.75f), from, length, 0)
                        }
                        val from = length
                        append("\n${peek.last.replace('\n', ' ').take(60)}")
                        setSpan(android.text.style.RelativeSizeSpan(0.68f), from, length, 0)
                        setSpan(android.text.style.ForegroundColorSpan(Color.argb(0xA6, 0xFF, 0xFF, 0xFF)), from, length, 0)
                    }
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                // Held: offers to take the room off this list (it is not deleted for anyone) and,
                // on the server's own network, to rename it for everyone.
                setOnLongClickListener {
                    val remove = "Leave Room" to { box: AppDialog ->
                        box.dialog.dismiss()
                        saveRooms(savedRooms().filter { it.name != room.name })
                        fillRooms()
                    }
                    // Notifications are per room: off mutes it while the app is in the background.
                    val muted = RoomWatchService.isMuted(this@MainActivity, room.name)
                    val notify = (if (muted) "Turn notifications on" else "Turn notifications off") to { box: AppDialog ->
                        box.dialog.dismiss()
                        RoomWatchService.setMuted(this@MainActivity, room.name, !muted)
                        if (muted) askToNotify()
                        RoomWatchService.start(this@MainActivity)
                        fillRooms()
                    }
                    appDialog(
                        roomTitleOf(room.name), null, emptyList(),
                        listOf(notify) +
                            // On the home network every room is on the list anyway, so there is no leaving
                            // one; renaming is part of managing it.
                            (if (onServerNetwork) listOf("Manage room" to { box: AppDialog -> box.dialog.dismiss(); manageRoom(room.name) })
                            else if (listed) listOf(remove) else emptyList()),
                        stacked = true,
                    )
                    true
                }
            }
            list.addView(row, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (56 * density).toInt(),
            ).apply { bottomMargin = (8 * density).toInt() })
        }
    }

    /** Whether the server refuses [password] for [room]: true or false, or null if it cannot be reached. */
    private suspend fun roomRefuses(server: String, room: String, password: String): Boolean? =
        withContext(Dispatchers.IO) {
            runCatching {
                val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?who=1")
                    .openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 6000
                connection.readTimeout = 6000
                // Only ever sent over https, the same as CallKey.sign.
                if (password.isNotEmpty()) connection.setRequestProperty("X-Call-Key", password)
                try {
                    when (connection.responseCode) {
                        200 -> false
                        401 -> true
                        else -> null
                    }
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

    /**
     * The plus button. On the server's own network it offers to join a room or create one;
     * anywhere else rooms cannot be created, so it goes straight to joining.
     */
    private fun onAddRoom() {
        // (Signing in and registering are on the page itself while nobody is signed in; signing
        // out is in the settings.)
        if (!onServerNetwork) return askRoom(create = false)
        appDialog(
            "", null, emptyList(),
            listOf(
                getString(R.string.rooms_join_title) to { box: AppDialog -> box.dialog.dismiss(); askRoom(create = false) },
                getString(R.string.rooms_create_title) to { box: AppDialog -> box.dialog.dismiss(); askRoom(create = true) },
            ),
            stacked = true,
        )
    }

    // Accounts. Someone may register a name and password; the owner approves it on the server's
    // admin page and picks its rooms. Signing in gives a key that opens just those rooms: it is
    // kept on this phone and used as those rooms' password, so they sit on the list of rooms
    // like any other. (See "Accounts" in server/serve-viewer.js; the web page does the same.)

    private fun accountKey(): String = prefs.getString("account_key", null).orEmpty()

    /** Makes the list of rooms match what the account may open: its rooms added, those taken away removed. */
    private fun keepAccountRooms(key: String, allowed: org.json.JSONArray?) {
        val rooms = List(allowed?.length() ?: 0) { allowed!!.getJSONObject(it) }
        rooms.forEach { setRoomTitle(it.optString("name"), it.optString("title")) }
        // (A room already on the list by its own password or link stays as it is. Not so the room
        // the app starts in, there by the password built into the app and not by anything this
        // person was given: signed in, the list is the account's.)
        val others = savedRooms().filter { it.password != key && it.password != BuildConfig.CALL_PASSWORD }
        saveRooms(rooms.map { it.optString("name") }.filter { name -> name.isNotEmpty() && others.none { it.name == name } }.map { SavedRoom(it, key) } + others)
    }

    /** The room this phone is in has left its list: moves to the first room that is on it. */
    private fun leaveLostRoom() {
        if (!outsideCall()) return
        val current = roomInput.text.toString().trim()
        val list = savedRooms() + serverRooms
        if (list.isEmpty() || list.any { it.name == current }) return
        val wasShowing = roomsShowing
        enterRoom(list.first())
        if (wasShowing) showRooms(true)
    }

    private fun forgetAccount() {
        val key = accountKey()
        if (key.isNotEmpty()) saveRooms(savedRooms().filter { it.password != key })
        prefs.edit().remove("account_key").remove("account_name").apply()
        if (roomsShowing) fillRooms()
    }

    private fun askSignIn() {
        val text = android.text.InputType.TYPE_CLASS_TEXT
        val nameField = dialogField("Name", text, 30)
        val passwordField = dialogField("Password", text or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD, 200)
        appDialog("Sign in", null, listOf(nameField, passwordField), listOf("Forgot" to { box: AppDialog -> box.dialog.dismiss(); askForgot() }, "Sign in" to { box: AppDialog ->
            val name = nameField.text.toString().trim()
            val password = passwordField.text.toString()
            if (name.isEmpty() || password.isEmpty()) box.say("Type your name and password.") else box.work {
                box.say("")
                val problem = signedIn(askRooms("-", "signin=1", "", org.json.JSONObject().put("name", name).put("password", password).toString()))
                if (problem.isEmpty()) box.dialog.dismiss() else box.say(problem)
            }
        }))
    }

    /** Acts on the server's answer to a sign-in: keeps the account and its rooms. Gives what to say if it did not get that far. */
    private fun signedIn(answer: Pair<Int, org.json.JSONObject>?): String {
        if (answer == null) return "Could not reach the server."
        if (answer.first != 200) return answer.second.optString("error").ifEmpty { "Wrong name or password." }
        val key = answer.second.optString("key")
        prefs.edit().putString("account_key", key).putString("account_name", answer.second.optString("name")).apply()
        keepAccountRooms(key, answer.second.optJSONArray("rooms"))
        leaveLostRoom()
        if (roomsShowing) fillRooms()
        if (answer.second.optJSONArray("rooms")?.length() == 0) return "Signed in, but no rooms have been set for this account yet."
        showNote("Signed in as ${answer.second.optString("name")}")
        return ""
    }

    /** The server's Google client ID; empty while signing in with Google is not switched on there. */
    private var googleClientId = ""

    /**
     * "Sign in with Google": the phone's own Google account sheet gives a signed note saying who
     * the person is, and the server checks it. The first time, that leaves an account waiting for
     * the owner's approval. (The web page does the same with Google's button.)
     */
    private fun googleSignIn() {
        fun tell(text: String) { appDialog("Sign in with Google", text, emptyList(), emptyList()) }
        if (googleBusy) return // a second press while the first is still under way
        googleBusy = true
        joinGoogle?.alpha = 0.5f
        lifecycleScope.launch {
            try { googleSignInNow(::tell) } finally { googleBusy = false; joinGoogle?.alpha = 1f }
        }
    }

    private var googleBusy = false

    private suspend fun googleSignInNow(tell: (String) -> Unit) {
        run {
            // The server's client ID is asked for now if it is not known yet, so that what went
            // wrong (no answer, or not set up there) can be said.
            if (googleClientId.isEmpty()) {
                val answer = askRooms("-", "google=1", "")
                    ?: return@run tell("Could not reach the server (${serverInput.text.toString().trim()}).")
                if (answer.first != 200) return@run tell(answer.second.optString("error").ifEmpty { "The server answered ${answer.first}." })
                googleClientId = answer.second.optString("clientId")
                if (googleClientId.isEmpty()) return@run tell("Signing in with Google is not set up on this server.")
            }
            val option = com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption.Builder(googleClientId).build()
            val request = androidx.credentials.GetCredentialRequest.Builder().addCredentialOption(option).build()
            val token = try {
                val got = androidx.credentials.CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, request)
                com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.createFrom(got.credential.data).idToken
            } catch (cancelled: androidx.credentials.exceptions.GetCredentialCancellationException) {
                // Backing out of the sheet says nothing. Google also reports it this way when it
                // refuses after an account was picked (most often: this app, by its package name
                // and signing fingerprint, is not registered as an Android client in the Google
                // Cloud project), and that is said.
                val why = cancelled.message.orEmpty()
                android.util.Log.w("X6Call", "Google sign-in cancelled: $why")
                if (why.contains("cancelled by the user", ignoreCase = true) || why.isBlank()) return@run
                return@run tell("Google did not finish the sign-in ($why). If you picked an account, this app is probably not registered yet as an Android client in the Google Cloud project.")
            } catch (problem: Exception) {
                android.util.Log.w("X6Call", "Google sign-in failed", problem)
                return@run tell("Google sign-in did not work on this phone. (${problem.message ?: problem.javaClass.simpleName})")
            }
            val problem = signedIn(askRooms("-", "gsignin=1", "", org.json.JSONObject().put("credential", token).toString()))
            if (problem.isNotEmpty()) tell(problem)
        }
    }

    /**
     * A forgotten password: the address given when registering is sent a link that opens the
     * call page on a card for choosing a new one. Where the server has no mail account, the owner
     * is shown that the person asked, and sets a new password for them.
     */
    private fun askForgot() {
        val emailField = dialogField("Email", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 120)
        appDialog("Reset Password", "Type the email address you registered with.", listOf(emailField), listOf("Send" to { box ->
            val email = emailField.text.toString().trim()
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) box.say("Type your email address.") else box.work {
                box.say("")
                val answer = askRooms("-", "forgot=1", "", org.json.JSONObject().put("email", email).toString())
                when {
                    answer == null -> box.say("Could not reach the server.")
                    answer.first != 200 -> box.say(answer.second.optString("error").ifEmpty { "That did not work." })
                    else -> {
                        box.dialog.dismiss()
                        appDialog(
                            "Reset Password",
                            if (answer.second.optBoolean("mail")) "If that address has an account, a link to choose a new password is on its way. It works for 30 minutes."
                            else "If that address has an account, the owner has been told and will give you a new password.",
                            emptyList(), emptyList(),
                        )
                    }
                }
            }
        }))
    }

    private fun askRegister() {
        val secret = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val nameField = dialogField("Name", android.text.InputType.TYPE_CLASS_TEXT, 30)
        val emailField = dialogField("Email", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 120)
        val passwordField = dialogField("Password (8 or more)", secret, 200)
        val againField = dialogField("Password again", secret, 200)
        appDialog(
            "Register", "Choose a name and a password. The email address is only for resetting a forgotten password. The owner has to approve the account before you can sign in.",
            listOf(nameField, emailField, passwordField, againField),
            listOf("Register" to { box ->
                val name = nameField.text.toString().trim()
                val password = passwordField.text.toString()
                when {
                    name.isEmpty() || password.isEmpty() -> box.say("Type a name and a password.")
                    !android.util.Patterns.EMAIL_ADDRESS.matcher(emailField.text.toString().trim()).matches() -> box.say("Type your email address.")
                    password != againField.text.toString() -> box.say("The two passwords are not the same.")
                    else -> box.work {
                        box.say("")
                        val answer = askRooms("-", "register=1", "", org.json.JSONObject().put("name", name).put("email", emailField.text.toString().trim()).put("password", password).toString())
                        when {
                            answer == null -> box.say("Could not reach the server.")
                            answer.first != 200 -> box.say(answer.second.optString("error").ifEmpty { "That did not work." })
                            else -> {
                                box.dialog.dismiss()
                                appDialog("Sent", "Your registration is waiting to be approved. Sign in once the owner has approved it.", emptyList(), emptyList())
                            }
                        }
                    }
                }
            }),
        )
    }

    private fun signOut() {
        val key = accountKey()
        lifecycleScope.launch {
            if (key.isNotEmpty()) askRooms("-", "signout=1", "", org.json.JSONObject().put("token", key).toString())
            forgetAccount()
            showNote("Signed out")
        }
    }

    /** Asks the server what the signed-in account may open now, so rooms given or taken away show up. */
    private suspend fun refreshAccount() {
        val key = accountKey()
        if (key.isEmpty()) return
        val answer = askRooms("-", "account=1", key) ?: return
        if (answer.first == 401) return forgetAccount() // signed out by the owner, or the account is gone
        if (answer.first == 200) keepAccountRooms(key, answer.second.optJSONArray("rooms"))
    }

    // The small boxes that ask for something (a room to join, a new name, a host's code) look
    // like the settings card: the same dark rounded panel, see-through fields and pill buttons.

    private inner class AppDialog(val dialog: android.app.Dialog, val say: (String) -> Unit) {
        var busy = false
        var showBusy: (Boolean) -> Unit = {}

        /** Runs [block] (asking the server, say); until it is done the box's buttons take no second press. */
        fun work(block: suspend () -> Unit) {
            if (busy) return
            busy = true
            showBusy(true)
            lifecycleScope.launch { try { block() } finally { busy = false; showBusy(false) } }
        }
    }

    /** A box to type in, as on the settings card. */
    private fun dialogField(hint: String, type: Int, maxLength: Int = 0) = EditText(this, null, 0, R.style.SettingsField).apply {
        this.hint = hint
        inputType = type
        setSingleLine()
        // A password is hidden as it is typed (making a field one line takes a password field's
        // dots away: they are put back), and an eye at the field's right end shows it, or hides
        // it again.
        if (type and android.text.InputType.TYPE_MASK_VARIATION == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            val dots = android.text.method.PasswordTransformationMethod.getInstance()
            transformationMethod = dots
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_eye, 0)
            @android.annotation.SuppressLint("ClickableViewAccessibility")
            setOnTouchListener { _, event ->
                val onEye = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) event.x <= paddingStart + 36 * resources.displayMetrics.density
                else event.x >= width - paddingEnd - 36 * resources.displayMetrics.density
                if (!onEye) return@setOnTouchListener false
                if (event.action == android.view.MotionEvent.ACTION_UP) {
                    val show = transformationMethod === dots
                    val at = selectionEnd
                    transformationMethod = if (show) android.text.method.SingleLineTransformationMethod.getInstance() else dots
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (show) R.drawable.ic_eye_off else R.drawable.ic_eye, 0)
                    setSelection(at.coerceIn(0, text.length))
                }
                true
            }
        }
        // Made with the settings style alone, the field has none of what a text field's usual
        // style gives it; without these it cannot take the focus from a tap, so no keyboard
        // comes up and nothing can be typed.
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = true
        isCursorVisible = true
        // Likewise the look: the app's ordinary letters (some kinds of field, such as a number or
        // a password, would otherwise pick their own), sitting in the middle of the field's height.
        typeface = android.graphics.Typeface.DEFAULT
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
        if (maxLength > 0) filters = arrayOf(android.text.InputFilter.LengthFilter(maxLength))
        val density = resources.displayMetrics.density
        layoutParams = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (48 * density).toInt(),
        ).apply { bottomMargin = (10 * density).toInt() }
    }

    /**
     * Shows a box with [title], an optional [message], [fields] and one pill button per entry of
     * [buttons] (the last is the main one, in green), after a Cancel. A button's action closes
     * the box itself when it is done, so the box can stay open to show what needs putting right.
     */
    private fun appDialog(
        title: String,
        message: String?,
        fields: List<View>,
        buttons: List<Pair<String, (AppDialog) -> Unit>>,
        stacked: Boolean = false,
    ): AppDialog {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val fill = android.widget.LinearLayout.LayoutParams.MATCH_PARENT
        val wrap = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        val dialog = android.app.Dialog(this)
        val card = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.settings_panel)
            setPadding(dp(20), dp(20), dp(20), dp(16))
        }
        // (No title for a menu whose buttons say it all.)
        if (title.isNotEmpty()) card.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, android.widget.LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(12) })
        if (message != null) {
            card.addView(TextView(this).apply {
                text = message
                setTextColor(Color.argb(0xCC, 0xFF, 0xFF, 0xFF))
                textSize = 15f
            }, android.widget.LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(14) })
        }
        fields.forEach { card.addView(it) }
        val error = TextView(this).apply {
            setTextColor(Color.rgb(0xFF, 0x9C, 0x94))
            visibility = View.GONE
        }
        if (!stacked) card.addView(error, android.widget.LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(10) })
        val box = AppDialog(dialog) { problem ->
            error.text = problem
            error.visibility = if (problem.isEmpty()) View.GONE else View.VISIBLE
        }

        fun pill(label: String, main: Boolean, onPress: () -> Unit) = android.widget.Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 16f
            setBackgroundResource(R.drawable.pill_input)
            if (main) backgroundTintList = ColorStateList.valueOf(COLOR_START_CALL)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            // One line always: a label that wrapped made its button sit lower than the others.
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(if (buttons.size > 1 && !stacked) 14 else 18), 0, dp(if (buttons.size > 1 && !stacked) 14 else 18), 0)
            setOnClickListener { onPress() }
        }
        val all = listOf(getString(android.R.string.cancel) to { _: AppDialog -> dialog.dismiss() }) + buttons
        val row = android.widget.LinearLayout(this).apply {
            orientation = if (stacked) android.widget.LinearLayout.VERTICAL else android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Stacked, the box is a menu of choices with no Cancel (a tap outside closes it); in a
        // row, Cancel is on the left and the main button, in green, on the right.
        val ordered = if (stacked) buttons else all
        ordered.forEach { (label, action) ->
            val main = !stacked && label == all.last().first
            val button = pill(label, main) { if (!box.busy) action(box) }
            // (In a row, the space between goes before the last button: Cancel and the others
            // keep to the left, the main button to the right.)
            if (!stacked && label == ordered.last().first) row.addView(View(this), android.widget.LinearLayout.LayoutParams(0, 1, 1f))
            row.addView(button, if (stacked) android.widget.LinearLayout.LayoutParams(fill, dp(48)).apply { if (row.childCount > 0) topMargin = dp(8) }
            else android.widget.LinearLayout.LayoutParams(wrap, dp(44)).apply { if (row.childCount > 0 && label != ordered.last().first) marginStart = dp(8) })
        }
        card.addView(row, android.widget.LinearLayout.LayoutParams(fill, wrap))
        box.showBusy = { working -> row.alpha = if (working) 0.5f else 1f }

        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(minOf(resources.displayMetrics.widthPixels - dp(32), dp(420)), wrap)
            if (fields.isNotEmpty()) setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dialog.show()
        // The keyboard is asked for outright, for the first field now and for any field when it
        // is tapped: the window's own "keyboard visible" setting is not always honoured (a box
        // opened straight after another one closed came up without it).
        val keyboard = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        fields.filterIsInstance<EditText>().forEach { field ->
            field.setOnClickListener { keyboard.showSoftInput(field, 0) }
            field.setOnFocusChangeListener { _, focused -> if (focused) field.post { keyboard.showSoftInput(field, 0) } }
        }
        fields.firstOrNull { it is EditText }?.let { first ->
            first.requestFocus()
            first.postDelayed({ keyboard.showSoftInput(first, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }, 250)
        }
        return box
    }

    /** Asks for a room's name and password, to join it or (with [create]) to make it. */
    private fun askRoom(create: Boolean) {
        val text = android.text.InputType.TYPE_CLASS_TEXT
        val nameField = dialogField(getString(R.string.room_hint), text or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS, 60)
        val passwordField = dialogField(
            getString(if (create) R.string.rooms_create_password_hint else R.string.rooms_password_hint),
            text or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        )
        appDialog(
            getString(if (create) R.string.rooms_create_title else R.string.rooms_join_title), null,
            listOf(nameField, passwordField),
            listOf(getString(if (create) R.string.rooms_create else R.string.rooms_join) to { box ->
                joinTypedRoom(
                    create, nameField.text.toString().trim(), passwordField.text.toString().trim(),
                    say = box.say, done = { box.dialog.dismiss() },
                )
            }),
        )
    }

    private fun joinTypedRoom(create: Boolean, name: String, password: String, say: (String) -> Unit, done: () -> Unit) {
        val server = serverInput.text.toString().trim()
        if (name.isBlank()) return say("Type the room's name.")
        say("")
        if (create) {
            // The typed name is the room's display name (spaces and all); the server gives the
            // room a plain name of its own, which is what the app then uses to reach it.
            lifecycleScope.launch {
                val made = askRooms("-", "create=1", accountKey(),org.json.JSONObject().put("title", name).put("password", password).toString())
                when {
                    made == null -> say("Could not reach the server.")
                    made.first != 200 -> say(made.second.optString("error").ifEmpty { "The server did not create the room." })
                    else -> {
                        done()
                        val room = made.second.optString("room")
                        setRoomTitle(room, made.second.optString("title"))
                        // The server answers with the room's password: the one typed, or the one it made up.
                        enterRoom(SavedRoom(room, made.second.optString("password")))
                    }
                }
            }
            return
        }
        lifecycleScope.launch {
            // What was typed is the display name, or the plain name: the server says which room it is.
            val found = askRooms("-", "find=" + java.net.URLEncoder.encode(name, "UTF-8"), password)
            val room = found?.takeIf { it.first == 200 }?.second?.optString("room").orEmpty()
                .ifEmpty { name.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,60}")) }.orEmpty() }
            if (found == null) return@launch say("Could not reach the server.")
            if (room.isEmpty()) return@launch say("Wrong room or password.")
            when (roomRefuses(server, room, password)) {
                true -> say("Wrong room or password.")
                null -> say("Could not reach the server.")
                false -> {
                    done()
                    found.second.optString("title").takeIf { found.first == 200 }?.let { setRoomTitle(room, it) }
                    enterRoom(SavedRoom(room, password))
                }
            }
        }
    }

    // A room's display name, which may have spaces and can be changed; the app reaches the room
    // by its plain name, which never changes. Kept as the server last told it (when the room was
    // created or joined, and by the list of rooms), and shown wherever the room is named.
    private fun roomTitleOf(room: String): String = prefs.getString("title_$room", null)?.takeIf { it.isNotBlank() } ?: room

    private fun setRoomTitle(room: String, title: String) {
        if (room.isEmpty() || title.isBlank() || title == prefs.getString("title_$room", room)) return
        prefs.edit().putString("title_$room", title).apply()
    }

    // Creating and renaming rooms: for phones on the same network as the server only. The server
    // decides that (see fromHome in server/serve-viewer.js); the app asks, and shows the plus
    // button and the "Create a room" tab when the answer is yes.

    private lateinit var addRoomButton: ImageButton
    private lateinit var roomTitle: TextView
    private var onServerNetwork = false

    /** On the server's own network: every room the server has. */
    private var serverRooms = emptyList<SavedRoom>()

    /**
     * One request about [room] to the server in the settings, with [password] where the server
     * is reached over https. Returns the status and what it said, or null if it did not answer.
     */
    private suspend fun askRooms(room: String, question: String, password: String, body: String? = null): Pair<Int, org.json.JSONObject>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val server = serverInput.text.toString().trim()
                val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?$question")
                    .openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 6000
                connection.readTimeout = 10_000
                if (password.isNotEmpty()) connection.setRequestProperty("X-Call-Key", password)
                try {
                    if (body != null) {
                        connection.requestMethod = "POST"
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.outputStream.use { it.write(body.toByteArray()) }
                    }
                    val status = connection.responseCode
                    val text = (if (status < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.readText().orEmpty()
                    status to (runCatching { org.json.JSONObject(text) }.getOrNull() ?: org.json.JSONObject())
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

    /** Asks the server whether this phone is on its network, and shows or hides what depends on it. */
    private fun checkServerNetwork() {
        lifecycleScope.launch {
            refreshAccount()
            // A room on this phone's list by its own password that the server now refuses (it was
            // deleted, or its password changed) leaves the list. It is remembered as gone, so the
            // app does not put the room it starts in back on the list. (An account's rooms are
            // kept right by refreshAccount; a server that cannot be reached refuses nothing.)
            val server = serverInput.text.toString().trim()
            if (server.matches(Regex("[A-Za-z0-9.-]+"))) {
                val key = accountKey()
                val refused = savedRooms().filter { (key.isEmpty() || it.password != key) && roomRefuses(server, it.name, it.password) == true }
                if (refused.isNotEmpty()) {
                    saveRooms(savedRooms().filter { saved -> refused.none { it.name == saved.name } })
                    prefs.edit().putStringSet("gone_rooms", prefs.getStringSet("gone_rooms", emptySet()).orEmpty() + refused.map { it.name }).apply()
                }
            }
            googleClientId = askRooms("-", "google=1", "")?.second?.optString("clientId").orEmpty()
            // (Whether this phone may create and manage rooms: the server goes by the signed-in
            // account, an admin's, and no longer by being on its network once its owner is set up.)
            val home = askRooms("-", "home=1", accountKey())?.second
            onServerNetwork = home?.optBoolean("home") == true
            waitingAccounts = if (onServerNetwork) home?.optInt("waiting") ?: 0 else 0
            showWaitingAccounts()
            // There the list shows every room on the server, not only those this phone has joined.
            val all = if (onServerNetwork) askRooms("-", "rooms=1", accountKey())?.second?.optJSONArray("rooms") else null
            serverRooms = List(all?.length() ?: 0) { index ->
                all!!.getJSONObject(index).let {
                    setRoomTitle(it.optString("name"), it.optString("title"))
                    SavedRoom(it.optString("name"), it.optString("password"))
                }
            }.filter { it.name.isNotEmpty() }
            // A room this phone has joined that the server no longer has was deleted (from "Manage
            // room", say), and leaves the list. (A renamed room is still there: only its display
            // name changes.)
            if (serverRooms.isNotEmpty()) {
                val mine = savedRooms()
                val now = mine.filter { saved -> serverRooms.any { it.name == saved.name } }
                if (now.size != mine.size) saveRooms(now)
            }
            leaveLostRoom()
            if (roomsShowing) fillRooms()
            showTopRow()
        }
    }

    /** "Join a host": the six-digit code the hosting phone shows, or its QR code on the same Wi-Fi. */
    private fun askHostCode() {
        val field = dialogField("000 000", android.text.InputType.TYPE_CLASS_NUMBER, 7)
        appDialog(
            "Join a host", getString(R.string.direct_join_message), listOf(field),
            listOf(
                getString(R.string.direct_join_scan) to { box ->
                    if (DirectCallActivity.onWifi(this)) { box.dialog.dismiss(); scanHostCode() }
                    else box.say(getString(R.string.direct_needs_wifi))
                },
                getString(R.string.direct_join_code) to { box ->
                    val call = DirectCallActivity.joinByCode(this, field.text.toString())
                    if (call != null) { box.dialog.dismiss(); startActivity(call) }
                    else box.say(getString(R.string.direct_bad_typed))
                },
            ),
        )
    }

    /** The camera screen that reads a hosting phone's code; a good code starts the direct call. */
    private val scanHost = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val scanned = result.data?.getStringExtra(ScanActivity.EXTRA_TEXT) ?: return@registerForActivityResult // backed out
        // A baby cam's code (a phone with the 360 camera answering by itself, see DirectCam): it
        // is watched with the ordinary call screen, pointed at that phone.
        if (scanned.startsWith(DirectCam.CODE_PREFIX)) {
            val (address, camRoom) = scanned.removePrefix(DirectCam.CODE_PREFIX).split(':').let { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
            if (address.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) && camRoom.matches(Regex("[A-Za-z0-9_-]{1,40}"))) {
                applyName()
                startActivity(WatchActivity.intent(this, address, camRoom, myName))
            } else android.widget.Toast.makeText(this, R.string.direct_bad_code, android.widget.Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        val call = DirectCallActivity.join(this, scanned)
        if (call != null) startActivity(call)
        else android.widget.Toast.makeText(this, R.string.direct_bad_code, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun scanHostCode() = scanHost.launch(Intent(this, ScanActivity::class.java))

    // endregion

    // region the screen outside a call
    //
    // Outside a call the room's chat fills the screen and the buttons under it join the call:
    // the green call button with voice only, the green camera with voice and video. The small
    // chat card that opens over the picture belongs to a call.

    /** True while this screen is not in a call (or starting one). */
    private fun outsideCall() = phase != Phase.STARTING_CALL && phase != Phase.IN_CALL

    /** Joins the room's call with the microphone on or off ([voice]) and the camera on or off ([video]). */
    private fun joinCall(voice: Boolean, video: Boolean) {
        microphoneMuted = !voice
        videoPaused = !video
        applyCallToggles()
        when (phase) {
            // One step does both: connect the camera, then start the call once video flows.
            Phase.DISCONNECTED -> readServerAndRoom()?.let { (server, room) ->
                if (findCameraUsbDevice() == null) {
                    // No 360 camera plugged in: the call goes ahead with this phone's own
                    // camera and microphone, as far as asked for.
                    applyName()
                    val share = listOfNotNull("audio".takeIf { voice }, "video".takeIf { video })
                    startActivity(WatchActivity.intent(this, server, room, myName, share.joinToString(",")))
                } else {
                    resumeCallWhenReady = true
                    connectCamera()
                }
            }
            Phase.READY -> startCall()
            else -> Unit
        }
    }

    /** Shows the chat the way the moment calls for: filling the screen outside a call, closed when one starts. */
    private fun showForPhase() {
        if (outsideCall()) {
            chatOverCall = false
            leaveChatOnBack.isEnabled = false
        }
        // (In a call, the back arrow puts the chat over the whole screen as well.)
        val outside = outsideCall() || chatOverCall
        if (outside != chatFillsScreen) {
            chatFillsScreen = outside
            findViewById<View>(R.id.chatClose).visibility = if (outside) View.GONE else View.VISIBLE
            // Outside a call only the two green buttons are left; the chat's own text field is on screen.
            muteButton.visibility = if (outside) View.GONE else View.VISIBLE
            chatButton.visibility = if (outside) View.GONE else View.VISIBLE
            arrangeControls()
            if (outside) {
                chatPanel.visibility = View.VISIBLE
                closeChatOnBack.isEnabled = false
                chatUnread = 0
                styleChatButton()
                topBar.removeCallbacks(hideControls)
                setControlsHidden(false)
                chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            } else {
                showChat(false)
            }
        }
        if (outsideCall()) lowPower.leave() // the call is over: nothing left to save power for
        if (!outsideCall() && roomsShowing) showRooms(false)
        backToRooms.isEnabled = outsideCall() && !roomsShowing
        showTopRow()
        applyCallToggles()
        showCallBar()
    }

    /** True while, in a call, the room's chat is over the whole screen and the call is a small picture floating over it. */
    private var chatOverCall = false

    private val leaveChatOnBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setChatOverCall(false)
    }

    /**
     * In a call: puts the room's chat over the whole screen with the call shrunk to a small
     * picture that floats over it, or goes back to the call. The call itself carries on.
     */
    private fun setChatOverCall(on: Boolean) {
        if (on == chatOverCall || (on && outsideCall())) return
        chatOverCall = on
        leaveChatOnBack.isEnabled = on
        showForPhase()
        findViewById<View>(R.id.root).post {
            arrangeFeeds()
            showWaiting()
            if (!on) showControls()
        }
    }

    /** How many are in the room's call, as the server last said (asked only while this phone is not in it). */
    private var callLive = 0

    /**
     * The green bar at the top right: outside the call, that one is going on in the room (a tap
     * joins with voice); in the call with the chat over the screen, the way back to the call.
     */
    private fun showCallBar() {
        val bar = findViewById<TextView>(R.id.callBar)
        val back = chatOverCall && !outsideCall()
        val show = (back || (callLive > 0 && outsideCall())) && !floating
        bar.visibility = if (show) View.VISIBLE else View.GONE
        bar.text = if (back) "Back to the call" else "Call in progress"
        if (show) bar.contentDescription = if (back) "You are still in the call. Tap to go back to it."
        else "Call in progress, ${if (callLive == 1) "1 person" else "$callLive people"}. Tap to join."
    }

    /**
     * The round buttons at the top left just now. Outside a call: settings and share. In a call
     * the settings are not needed, so: screen lock, share, and (once the call is up) the view lock.
     */
    private fun topRowButtons(): List<View> = when {
        roomsShowing -> listOf(settingsButton) // the list of rooms: the settings live there
        // A room's start screen: back to the list, and the room's name (a tap offers to share it).
        outsideCall() -> listOf(backButton, roomTitle)
        // In a call with the room's chat over the whole screen: the room's name (the green bar,
        // the small picture or Back returns to the call).
        chatOverCall -> listOf(roomTitle)
        // In a call the back arrow goes to that chat; the call carries on as a small picture.
        // (The padlock's menu has the view lock, the viewpoints, following movement, the screen
        // lock and low-power mode.)
        phase == Phase.IN_CALL -> listOf(backButton, shareButton, aimButton)
        else -> listOf(backButton, lockButton, shareButton)
    }

    private lateinit var lowPowerButton: ImageButton

    /** Low-power mode: dark screen, and this phone stops drawing the call's pictures (it still sends its own). */
    private val lowPower by lazy {
        LowPower(this, toggleMic = { muteButton.performClick() }) { on ->
            (remoteFeeds + selfFeed).forEach { it.paused = on }
        }.also { it.showMic(microphoneMuted) }
    }

    /** Where the top row starts, set by arrangeFeeds (it steps aside for the tiles). */
    private var topRowStart = -1

    /** Shows the top row's buttons side by side from where the settings button sits, and hides the others. */
    private fun showTopRow() {
        if (topRowStart < 0) topRowStart = (settingsButton.layoutParams as FrameLayout.LayoutParams).leftMargin
        val top = (settingsButton.layoutParams as FrameLayout.LayoutParams).topMargin
        val row = topRowButtons()
        val step = (48 * resources.displayMetrics.density).toInt()
        showWhoHere()
        for (button in listOf(settingsButton, backButton, roomTitle, lockButton, shareButton, aimButton, spotsButton, lowPowerButton)) {
            val index = row.indexOf(button)
            val show = index >= 0 && !floating
            if (show && button.visibility == View.GONE) button.alpha = if (controlsHidden) 0f else 1f
            if (!show) button.visibility = View.GONE
            else if (button.visibility == View.GONE) button.visibility = if (controlsHidden) View.INVISIBLE else View.VISIBLE
            if (index >= 0) {
                (button.layoutParams as FrameLayout.LayoutParams).apply {
                    topMargin = top
                    leftMargin = topRowStart + index * step
                    marginStart = leftMargin
                }
                button.requestLayout()
            }
        }
        // The plus (create a room) keeps its own place, top right of the list of rooms.
        if (::addRoomButton.isInitialized) {
            addRoomButton.visibility = if (roomsShowing && !floating) View.VISIBLE else View.GONE
        }
    }

    private var chatFillsScreen = false

    /** The chat card's place: the whole screen clear of the buttons outside a call, a small card in one. */
    private fun layoutChat() {
        val rotation = screenRotation()
        val density = resources.displayMetrics.density
        val fill = FrameLayout.LayoutParams.MATCH_PARENT
        // A little clear of the screen's edges, so that it reads as a rounded card.
        val edge = (8 * density).toInt()
        chatPanel.layoutParams = if (chatFillsScreen) {
            // Under the top row: settings, lock and share on the left, the two green buttons on the right.
            FrameLayout.LayoutParams(fill, fill).apply { setMargins(edge, (64 * density).toInt(), edge, edge) }
        } else {
            // The chat runs along the bottom, or down the side the controls are on when sideways.
            when (rotation) {
                android.view.Surface.ROTATION_90 -> FrameLayout.LayoutParams((320 * density).toInt(), fill, Gravity.END)
                android.view.Surface.ROTATION_270 -> FrameLayout.LayoutParams((320 * density).toInt(), fill, Gravity.START)
                else -> FrameLayout.LayoutParams(fill, (300 * density).toInt(), Gravity.BOTTOM)
            }.apply { setMargins(edge, edge, edge, edge) }
        }
    }

    /** Asks whether to update, if the server has a newer build; false if there was nothing to ask. */
    private suspend fun updateOffered(): Boolean {
        val server = serverInput.text.toString().trim()
        val room = roomInput.text.toString().trim()
        if (!server.matches(Regex("[A-Za-z0-9.-]+")) || !room.matches(Regex("[A-Za-z0-9_-]+"))) return false
        val offered = askServer(server, room, "appVersion=1") ?: return false
        if (offered.optInt("code") <= BuildConfig.VERSION_CODE || isFinishing || phase == Phase.IN_CALL) return false
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.update_title)
            .setMessage(R.string.update_explain)
            .setNegativeButton(R.string.update_later, null)
            .setPositiveButton(R.string.update_now) { _, _ ->
                lifecycleScope.launch {
                    // The server hands the app only to someone allowed into a room: a short-lived ticket.
                    val ticket = askServer(server, room, "app=1")?.optString("ticket").orEmpty()
                    if (ticket.isEmpty()) {
                        render("Could not get the update from $server.")
                        return@launch
                    }
                    val folder = if (CallAddress.isPublic(server)) "/call" else ""
                    val link = "${CallAddress.site(server)}$folder/app/$ticket/x6-360-call.apk"
                    installUpdate(link, offered.optInt("code"))
                }
            }
            .show()
        return true
    }

    /**
     * Downloads the new build into the app's own cache and hands it to Android to install. It is
     * kept there, not in Downloads, so that the app can delete it once the update is in
     * (deleteInstalledUpdates); its name carries the build it is.
     */
    private suspend fun installUpdate(link: String, code: Int) {
        render("Downloading the update…")
        val file = java.io.File(java.io.File(cacheDir, UPDATE_FOLDER).apply { mkdirs() }, "360-call-$code.apk")
        val fetched = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val connection = java.net.URL(link).openConnection() as java.net.HttpURLConnection
                try {
                    check(connection.responseCode == 200)
                    connection.inputStream.use { from -> file.outputStream().use { from.copyTo(it) } }
                } finally {
                    connection.disconnect()
                }
            }.isSuccess
        }
        if (!fetched) {
            file.delete()
            render("Could not download the update.")
            return
        }
        render("Update downloaded.")
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "app.x6call.photos", file)
        val install = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(install) }.onFailure { render("This phone could not open the update.") }
    }

    /** Deletes downloaded updates that are this build or older: they are installed, so no longer needed. */
    private fun deleteInstalledUpdates() {
        java.io.File(cacheDir, UPDATE_FOLDER).listFiles()?.forEach { file ->
            val code = Regex("360-call-(\\d+)\\.apk").matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()
            if (code == null || code <= BuildConfig.VERSION_CODE) file.delete()
        }
    }

    // endregion

    // region the streamer's hold on the view
    //
    // Everyone watching the 360 picture looks the same way (see handleLooks in serve-viewer.js).
    // This phone, which has the camera, can point that view by touching its own 360 picture,
    // and lock it so that nobody watching can turn it away.

    private lateinit var aimButton: ImageButton
    private lateinit var aimMarker: View
    private val hostLookId = "host-" + java.util.UUID.randomUUID().toString().take(8)
    /** True while the view is locked to where this phone points it. */
    private var viewLocked = false
    /** Where the view points, as the server last said (or this phone just asked): radians. */
    private var viewYaw = 0.0
    private var viewPitch = 0.0
    /** A direction this phone has asked for and the server has not been told yet. */
    private var askedYaw: Double? = null
    private var askedPitch: Double? = null
    private var unlockAsked = false
    private val tellLook = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /**
     * Turns everyone's view by a drag of [dx], [dy] pixels across this phone's 360 picture, which
     * shows that same view: the picture follows the finger, as it does for the people watching.
     */
    private fun turnViewBy(dx: Float, dy: Float) {
        if (selfFeed.height == 0) return
        val radiansPerPixel = (Math.PI / 2) / selfFeed.height // the picture is 90 degrees tall
        viewYaw -= dx * radiansPerPixel
        viewPitch = (viewPitch + dy * radiansPerPixel).coerceIn(-1.4, 1.4)
        selfFeed.look(viewYaw, viewPitch, atOnce = true)
        sharpView?.aim(viewYaw, viewPitch)
        askedYaw = viewYaw
        askedPitch = viewPitch
        turnedByHandAt = android.os.SystemClock.elapsedRealtime()
        tellLook.trySend(Unit)
    }

    // "Follow movement": while it is on, everyone's view turns by itself to where something is
    // moving in the 360 picture (see MotionTracker). It waits a few seconds after anyone turns
    // the view by hand, here or on a screen that is watching, and is off again when the call ends.

    private val motionTracker = MotionTracker()
    @Volatile private var followingMovement = false
    /** When the view was last turned by hand, by this phone or by someone watching. */
    @Volatile private var turnedByHandAt = 0L

    private fun setFollowingMovement(on: Boolean) {
        followingMovement = on
        motionTracker.forget()
        lastingMovement = null
        panArrivedAt = 0
        sceneBusyAt = 0
        selfFeed.watcher = if (!on) null else { frame ->
            if (android.os.SystemClock.elapsedRealtime() - turnedByHandAt < 5000) motionTracker.forget()
            // (A frame that cannot be read is skipped: it must never stop the call's picture.)
            else runCatching { motionTracker.find(frame, viewYaw, viewPitch) }.getOrNull()
                ?.let { found -> runOnUiThread { lookAtMovement(found) } }
        }
        peopleJob?.cancel()
        motionTracker.people = emptyList()
        if (on) peopleJob = lifecycleScope.launch { lookForPeople() }
    }

    private var peopleJob: kotlinx.coroutines.Job? = null
    private var peopleFinder: PeopleFinder? = null

    /**
     * About once a second, looks for people in this phone's own picture of the view (it shows
     * what everyone sees) and tells the tracker where they are: the view is held on a scene only
     * while a person is moving in it.
     */
    private suspend fun lookForPeople() {
        val finder = peopleFinder ?: withContext(Dispatchers.Default) { PeopleFinder(this@MainActivity) }.also { peopleFinder = it }
        if (!finder.working) return
        while (true) {
            delay(1000)
            if (phase != Phase.IN_CALL || selfFeed.paused || selfFeed.width == 0 || selfFeed.height == 0) continue
            val across = 480
            val down = (across * selfFeed.height / selfFeed.width).coerceIn(120, 960)
            val picture = runCatching { selfFeed.getBitmap(across, down) }.getOrNull() ?: continue
            val yaw = viewYaw
            val pitch = viewPitch
            // (The picture is 90 degrees tall: see LookDrawer.)
            val seen = withContext(Dispatchers.Default) { runCatching { finder.find(picture, yaw, pitch, 1.0) }.getOrDefault(emptyList()) }
            picture.recycle()
            if (seen.isNotEmpty()) {
                motionTracker.people = seen
                motionTracker.peopleAt = android.os.SystemClock.elapsedRealtime()
            }
        }
    }

    private fun lookAtMovement(found: MotionTracker.Found) {
        if (!followingMovement || phase != Phase.IN_CALL) return
        val time = android.os.SystemClock.elapsedRealtime()
        fun farTo(place: MotionTracker.Place) = kotlin.math.hypot(MotionTracker.shortWay(place.yaw - viewYaw), place.pitch - viewPitch)
        val near = found.near
        val away = found.away
        // The scene being shown is still busy while a person in it moves a fair part of what moves elsewhere.
        if (found.here > 0 && (away == null || found.here >= away.weight * 0.35)) sceneBusyAt = time
        // A pan to a new scene is finished before anything else is thought about.
        if (panSwitching) return
        if (away != null && farTo(away) > PAN_SAME_SCENE) {
            // Short activity gets no attention: the movement has to keep going in about the same
            // place for a while (someone walking past a doorway does not count; someone who
            // comes in and stays does) before the view leaves what it is showing.
            val seen = lastingMovement
            val same = seen != null && time - seen.last < LASTING_GAP_MS &&
                kotlin.math.hypot(MotionTracker.shortWay(away.yaw - seen.yaw), away.pitch - seen.pitch) < PAN_SAME_SCENE
            val going = if (same) seen!!.copy(yaw = away.yaw, pitch = away.pitch, last = time, times = seen.times + 1)
            else LastingMovement(away.yaw, away.pitch, since = time, last = time, times = 1)
            lastingMovement = going
            // The scene being shown gets its time first, and the view stays while a person is
            // still moving in it: it leaves only once they have stopped, or slowed to well under
            // what goes on at the new place. (Other movement in view, a television or a fan,
            // does not keep it.)
            if (time - going.since >= LASTING_MS && going.times >= LASTING_TIMES &&
                time - panArrivedAt >= PAN_HOLD_MS && time - sceneBusyAt >= SCENE_QUIET_MS
            ) {
                panSwitching = true
                lastingMovement = null
                panTo = away.yaw to away.pitch
                if (panJob?.isActive != true) panJob = lifecycleScope.launch { pan() }
                return
            }
        }
        // Smaller turns just keep up with whatever is moving in the scene being shown.
        if (near != null && farTo(near) > 0.2) {
            panTo = near.yaw to near.pitch
            if (panJob?.isActive != true) panJob = lifecycleScope.launch { pan() }
        }
    }

    private val PAN_SAME_SCENE = 0.6 // radians: a turn bigger than this is a change of scene
    private val PAN_HOLD_MS = 5000L  // a scene is shown at least this long before the view leaves it
    private val PAN_PACE = 0.6       // radians a second: the pan's steady pace (about 35 degrees a second)
    private val PAN_PICKUP = 0.8     // radians a second, each second: how gently the pan starts
    private val LASTING_MS = 2500L     // movement somewhere new must keep going this long to draw the view
    private val LASTING_TIMES = 5      // and be seen in at least this many looks in that time
    private val LASTING_GAP_MS = 1300L // a pause longer than this and the movement counts as over
    /** Movement somewhere other than the scene being shown: where, since when, and how often seen. */
    private data class LastingMovement(val yaw: Double, val pitch: Double, val since: Long, val last: Long, val times: Int)
    private var lastingMovement: LastingMovement? = null
    private val SCENE_QUIET_MS = 2000L // the scene shown must have been quiet this long before the view leaves it
    private var sceneBusyAt = 0L
    private var panTo: Pair<Double, Double>? = null
    private var panJob: kotlinx.coroutines.Job? = null
    private var panSwitching = false
    private var panArrivedAt = 0L

    /**
     * Turns everyone's view to [panTo] as a camera on a tripod is turned by hand: it starts
     * gently, keeps a steady pace and slows into its place. Each small step is told to the
     * server, and the screens watching glide from one step to the next.
     */
    private suspend fun pan() {
        var speed = 0.0 // radians a second
        var then = android.os.SystemClock.elapsedRealtime()
        try {
            while (true) {
                delay(50)
                val now = android.os.SystemClock.elapsedRealtime()
                val seconds = ((now - then) / 1000.0).coerceAtMost(0.2)
                then = now
                val (yaw, pitch) = panTo ?: return
                // A turn by hand, here or on a screen watching, ends the pan where it is.
                if (!followingMovement || phase != Phase.IN_CALL || now - turnedByHandAt < 5000) return
                val turn = MotionTracker.shortWay(yaw - viewYaw)
                val rise = pitch - viewPitch
                val far = kotlin.math.hypot(turn, rise)
                if (far < 0.004) {
                    if (panSwitching) panArrivedAt = now
                    return
                }
                speed = minOf(speed + PAN_PICKUP * seconds, PAN_PACE, maxOf(0.03, far * 1.6))
                val step = minOf(far, speed * seconds) / far
                viewYaw += turn * step
                viewPitch += rise * step
                selfFeed.look(viewYaw, viewPitch, atOnce = false) // the picture smooths the steps out
                sharpView?.aim(viewYaw, viewPitch)
                askedYaw = viewYaw
                askedPitch = viewPitch
                tellLook.trySend(Unit)
            }
        } finally {
            panTo = null
            panSwitching = false
        }
    }

    private lateinit var spotsButton: ImageButton

    /**
     * One request about the room's saved viewpoints (see "spots" in server/serve-viewer.js): the
     * list, or with [name] and [body] a viewpoint saved or removed. Returns the status and the
     * answer, or null if the server could not be reached.
     */
    private suspend fun askSpots(name: String? = null, body: org.json.JSONObject? = null): Pair<Int, org.json.JSONObject>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val server = serverInput.text.toString().trim()
                val room = roomInput.text.toString().trim()
                val question = if (name == null) "spots=1" else "spot=" + java.net.URLEncoder.encode(name, "UTF-8")
                val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?$question").openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                CallKey.sign(connection)
                try {
                    if (body != null) {
                        connection.requestMethod = "POST"
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.outputStream.use { it.write(body.toString().toByteArray()) }
                    }
                    val status = connection.responseCode
                    val text = (if (status < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.readText().orEmpty()
                    status to (runCatching { org.json.JSONObject(text) }.getOrNull() ?: org.json.JSONObject())
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

    /**
     * The room's saved viewpoints, as the people watching have them in their room menu: a tap
     * turns everyone's view there (this phone, having the camera, is never refused), and the view
     * as it points now can be saved under a name, or a saved one removed.
     */
    private fun showViewpoints() {
        lifecycleScope.launch {
            // (Without the server the menu still has the lock and following movement.)
            val heard = askSpots()
            val list = heard?.second?.optJSONArray("spots")
            val spots = List(list?.length() ?: 0) { list!!.getJSONObject(it) }
            val lock = (if (viewLocked) "Unlock the view" else "Lock the view") to { box: AppDialog ->
                box.dialog.dismiss()
                setViewLocked(!viewLocked)
            }
            val go = spots.map { spot ->
                spot.optString("name") to { box: AppDialog ->
                    box.dialog.dismiss()
                    viewYaw = spot.optDouble("yaw", viewYaw)
                    viewPitch = spot.optDouble("pitch", viewPitch)
                    selfFeed.look(viewYaw, viewPitch, atOnce = false)
                    sharpView?.aim(viewYaw, viewPitch)
                    askedYaw = viewYaw
                    askedPitch = viewPitch
                    tellLook.trySend(Unit)
                    showNote("Looking at ${spot.optString("name")}.")
                }
            }
            val save = "Save this view" to { box: AppDialog ->
                box.dialog.dismiss()
                val nameField = dialogField("Name, such as crib or door", android.text.InputType.TYPE_CLASS_TEXT, 24)
                appDialog("Save this view", null, listOf(nameField), listOf("Save" to { ask ->
                    val name = nameField.text.toString().trim()
                    if (name.isNotEmpty()) lifecycleScope.launch {
                        val saved = askSpots(name, org.json.JSONObject().put("yaw", viewYaw).put("pitch", viewPitch))
                        if (saved?.first == 200) {
                            ask.dialog.dismiss()
                            showViewpoints()
                        } else ask.say(saved?.second?.optString("error").orEmpty().ifEmpty { "It could not be saved." })
                    }
                }))
                Unit
            }
            val remove = "Remove a viewpoint" to { box: AppDialog ->
                box.dialog.dismiss()
                appDialog("Remove a viewpoint", null, emptyList(), spots.map { spot ->
                    spot.optString("name") to { ask: AppDialog ->
                        ask.dialog.dismiss()
                        lifecycleScope.launch {
                            askSpots(spot.optString("name"), org.json.JSONObject().put("remove", true))
                            showViewpoints()
                        }
                        Unit
                    }
                }, stacked = true)
                Unit
            }
            val follow = (if (followingMovement) "Follow movement   ✓" else "Follow movement") to { box: AppDialog ->
                box.dialog.dismiss()
                setFollowingMovement(!followingMovement)
                showNote(
                    if (followingMovement) "Following movement: the view turns to where something moves, for everyone."
                    else "No longer following movement.",
                )
            }
            appDialog(
                "View and screen",
                when {
                    heard == null -> "The saved viewpoints could not be fetched: the server did not answer."
                    spots.isEmpty() -> "No viewpoints saved yet. Turn the view to a place worth coming back to and save it."
                    else -> null
                },
                emptyList(),
                listOf(lock) + go + (if (heard == null) emptyList() else listOf(save)) + (if (spots.isEmpty()) emptyList() else listOf(remove)) + follow +
                    ("Lock the screen" to { box: AppDialog -> box.dialog.dismiss(); inputLock.lock() }) +
                    ("Low-power mode" to { box: AppDialog -> box.dialog.dismiss(); lowPower.enter() }) +
                    ((if (soundOff) "Turn sound on" else "Turn sound off") to { box: AppDialog ->
                        box.dialog.dismiss()
                        soundOff = !soundOff
                        publisher?.soundOff = soundOff
                        log(if (soundOff) "Sound off: the others are not played on this phone" else "Sound on")
                    }) +
                    ((if (screenPlace != 0 || ScreenShareService.running) "Stop sharing your screen" else "Share your screen") to { box: AppDialog ->
                        box.dialog.dismiss()
                        shareScreen()
                    }) +
                    // Once the screen is shared: whether others may be allowed to tap on this phone,
                    // a switch in the phone's Accessibility settings, which only its owner can flip.
                    if (screenPlace == 0 && !ScreenShareService.running) emptyList() else listOf((if (RemoteControlService.running != null) "Remote control   ✓" else "Remote control") to { box: AppDialog ->
                        box.dialog.dismiss()
                        appDialog(
                            "Remote control",
                            (if (RemoteControlService.running != null) "It is switched on. " else "It is switched off. ") +
                                "While you share your screen, someone in the call can ask to control this phone, and you allow them or not. " +
                                "The switch is \"360 Call remote control\" in the phone's Accessibility settings.",
                            emptyList(),
                            listOf(
                                "Close" to { ask: AppDialog -> ask.dialog.dismiss() },
                                "Open settings" to { ask: AppDialog ->
                                    ask.dialog.dismiss()
                                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                                    Unit
                                },
                            ),
                        )
                        Unit
                    }),
                stacked = true,
            )
        }
    }

    /** The marker showed where the view pointed on the flat picture; the picture now shows the view itself. */
    private fun placeAimMarker() {
        aimMarker.visibility = View.GONE
    }

    private fun setViewLocked(locked: Boolean) {
        viewLocked = locked
        if (!locked) unlockAsked = true
        aimButton.backgroundTintList = ColorStateList.valueOf(if (locked) Color.WHITE else COLOR_CONTROL)
        aimButton.imageTintList = ColorStateList.valueOf(if (locked) Color.BLACK else Color.WHITE)
        aimButton.setImageResource(if (locked) R.drawable.ic_view_360_off else R.drawable.ic_view_360)
        render(if (locked) "View locked. Drag your picture to turn everyone's view." else "View unlocked: viewers can turn it again.")
        tellLook.trySend(Unit)
    }

    /** Tells the server where this phone points the view and whether it is locked, and hears where it points now. */
    private suspend fun followHostLook(server: String, room: String) {
        while (true) {
            val yaw = askedYaw
            val pitch = askedPitch
            val unlock = unlockAsked
            askedYaw = null
            askedPitch = null
            unlockAsked = false
            val body = org.json.JSONObject().put("host", true).put("name", myName.ifBlank { "The camera" })
            if (viewLocked) body.put("lock", true) else if (unlock) body.put("lock", false)
            if (yaw != null && pitch != null) body.put("yaw", yaw).put("pitch", pitch)
            val heard = withContext(Dispatchers.IO) {
                runCatching {
                    val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?look=$hostLookId")
                        .openConnection() as java.net.HttpURLConnection
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    CallKey.sign(connection)
                    // (Read to the end and closed, not disconnected: the next post, a moment
                    // later during a pan, then goes over the same connection and arrives sooner.)
                    connection.outputStream.use { it.write(body.toString().toByteArray()) }
                    org.json.JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                }.getOrNull()
            }
            // Unless this phone has just asked for somewhere new, the marker follows the server.
            if (heard != null && askedYaw == null) {
                val saidYaw = heard.optDouble("yaw", viewYaw)
                val saidPitch = heard.optDouble("pitch", viewPitch)
                // Someone watching turned the view: following movement waits, as for a turn made here.
                if (kotlin.math.hypot(MotionTracker.shortWay(saidYaw - viewYaw), saidPitch - viewPitch) > 0.02) {
                    turnedByHandAt = android.os.SystemClock.elapsedRealtime()
                }
                viewYaw = saidYaw
                viewPitch = saidPitch
                selfFeed.look(viewYaw, viewPitch, atOnce = false)
            }
            placeAimMarker()
            kotlinx.coroutines.withTimeoutOrNull(1000) { tellLook.receive() }
        }
    }

    // endregion

    /** Writes each person's first letter on their tile, or draws a person while the name is unknown. */
    private fun showPlaceNames(names: Map<Int, String>) {
        remoteAvatars.forEachIndexed { index, avatar ->
            val name = names[index + 1].orEmpty().trim()
            val letter = if (name.isEmpty()) "" else name.substring(0, name.offsetByCodePoints(0, 1)).uppercase()
            if (avatar.text.toString() != letter) avatar.text = letter
            avatar.contentDescription = name
            // The person sits in the middle of the tile, where the letter would be.
            avatar.foreground = if (letter.isNotEmpty()) null else
                android.graphics.drawable.InsetDrawable(
                    androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_person),
                    (24 * resources.displayMetrics.density).toInt(),
                )
        }
    }

    /** Asks the server, every few seconds, who is in which place; see handleWho in serve-viewer.js. */
    private suspend fun followPlaceNames(server: String, room: String) {
        try {
        while (true) {
            val names = withContext(Dispatchers.IO) {
                runCatching {
                    // ("in" tells the server this phone is in the call, for the others' green bar.)
                    // ("as" says who this is, for the line on everyone's screen that says who is in the room.)
                    val me = java.net.URLEncoder.encode(myName.ifBlank { "The camera" }, "UTF-8")
                    val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?who=1&in=host-${Device.by(this@MainActivity)}&as=$me")
                        .openConnection() as java.net.HttpURLConnection
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000
                    CallKey.sign(connection)
                    try {
                        val heard = org.json.JSONObject(connection.inputStream.bufferedReader().readText())
                        // Everyone in the call, on whichever device and whether or not they send
                        // anything; the count includes this phone.
                        othersInCall = (heard.optInt("live") - 1).coerceAtLeast(0)
                        val found = heard.optJSONObject("names")
                        buildMap {
                            found?.keys()?.forEach { place -> place.toIntOrNull()?.let { put(it, found.optString(place)) } }
                        }
                    } finally {
                        connection.disconnect()
                    }
                }.getOrNull()
            }
            if (names != null) showPlaceNames(names)
            showWaiting()
            delay(3000)
        }
        } finally {
            // The call is over: say so, so that nobody's chat goes on showing "Call in progress"
            // until the server forgets this phone by itself.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                runCatching {
                    val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?who=1&out=host-${Device.by(this@MainActivity)}")
                        .openConnection() as java.net.HttpURLConnection
                    connection.connectTimeout = 3000
                    connection.readTimeout = 3000
                    CallKey.sign(connection)
                    try { connection.inputStream.close() } finally { connection.disconnect() }
                }
            }
        }
    }
    private val remoteHasVideo = BooleanArray(PLACES)
    /** The feed the user tapped to see full screen; otherwise the app picks one. */
    private var chosenLarge: FeedView? = null
    private lateinit var topBar: View
    private lateinit var controlBar: View

    // Text chat and the name this person goes by in it.
    private lateinit var nameInput: EditText
    private lateinit var chatButton: ImageButton
    private lateinit var chatPanel: View
    private lateinit var chatMessages: android.widget.LinearLayout
    private lateinit var chatEmpty: View
    /** The like while its button is held: it grows here before it is sent. */
    private lateinit var likePreview: android.widget.ImageView

    /** The card that picks a room's like: the four drawings in a row, no words; a tap outside closes it. */
    private fun chooseLike(room: String) = pickIcon(LIKES, LIKE_NAMES, likeNow(), emptyList()) { like ->
        prefs.edit().putString("like_$room", like).apply()
        refreshLikeButton()
    }

    /** A button under the icons of [pickIcon]; [danger] ones (Delete) are written in red. */
    private class IconAction(val label: String, val danger: Boolean = false, val run: () -> Unit)

    /**
     * A small card with [kinds] in a row to pick from (the app's own drawing where there is one,
     * the phone's emoji otherwise), [now] standing out, and [actions] as buttons in a row under
     * them. Used for a room's like button and for a message's menu.
     */
    private fun pickIcon(kinds: List<String>, names: List<String>, now: String?, actions: List<IconAction>, onPick: (String) -> Unit) {
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val dialog = android.app.Dialog(this)
        val card = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.settings_panel)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        card.addView(row)
        if (actions.isNotEmpty()) {
            val buttons = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            actions.forEachIndexed { i, action ->
                buttons.addView(android.widget.Button(this).apply {
                    text = action.label
                    isAllCaps = false
                    textSize = 16f
                    setTextColor(if (action.danger) Color.rgb(0xFF, 0x9C, 0x94) else Color.WHITE)
                    setBackgroundResource(R.drawable.pill_input)
                    stateListAnimator = null
                    minWidth = 0
                    minimumWidth = 0
                    setOnClickListener { dialog.dismiss(); action.run() }
                }, android.widget.LinearLayout.LayoutParams(0, dp(46), 1f).apply { if (i > 0) marginStart = dp(8) })
            }
            card.addView(buttons, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(12) })
        }
        val side = if (kinds.size > 4) 46 else 60
        kinds.forEachIndexed { i, kind ->
            // The one in use stands out a little.
            val back = ColorStateList.valueOf(if (kind == now) Color.argb(0x66, 0xFF, 0xFF, 0xFF) else COLOR_CONTROL)
            val drawn = LikeIcons.drawn(kind)
            val button: View = if (drawn != null) ImageButton(this).apply {
                setImageResource(drawn)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(dp(side / 5), dp(side / 5), dp(side / 5), dp(side / 5))
            } else TextView(this).apply {
                text = kind
                textSize = side * 0.42f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }
            button.contentDescription = names[i]
            button.setBackgroundResource(R.drawable.round_button)
            button.backgroundTintList = back
            button.setOnClickListener {
                dialog.dismiss()
                onPick(kind)
            }
            row.addView(button, android.widget.LinearLayout.LayoutParams(dp(side), dp(side)).apply { if (i > 0) marginStart = dp(if (kinds.size > 4) 6 else 10) })
        }
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(card)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    /** How wide and high a like is in the chat, in pixels, at [size] times its normal size. */
    private fun likePx(size: Float): Int =
        (LIKE_TEXT_SP * size.coerceIn(1f, LIKE_MAX_SIZE) * resources.displayMetrics.density).toInt()
    private var likeGrowth: android.animation.ValueAnimator? = null
    /** Shows the room's like on the send button again, after the room or its like has changed. */
    private var refreshLikeButton: () -> Unit = {}

    /** The like this phone sends in the room it is in: chosen from the room's menu, kept per room. */
    private fun likeNow(): String =
        prefs.getString("like_" + roomInput.text.toString().trim(), null)?.takeIf { it in LIKES } ?: LIKE

    /** When the last message shown was sent; messages a while apart get the time between them. */
    private var lastChatTime = 0L
    private var likeSize = 1f // how large the held like has grown, as a multiple of its normal size
    private var likeHeld = false
    /** Who wrote the bubble above, so a run of messages from one person carries their name once. */
    private var lastChatName: String? = null
    private lateinit var chatScroll: ScrollView
    private lateinit var chatInput: EditText
    private val chat = ChatClient { chatUrl() }
    private var myName = ""
    /** Messages that arrived while the chat was closed. */
    private var chatUnread = 0
    /** The see-through cover behind the open settings card; a tap on it closes the settings. */
    private val setupScrim: View by lazy { findViewById(R.id.setupScrim) }
    private val closeSetupOnBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showSetup(false)
    }
    private val closeChatOnBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showChat(false)
    }

    /** How far the grid can be scrolled (zero or negative), and along which axis. */
    private var gridScrollLimit = 0f
    private var gridSideways = false
    /** How far the grid of small tiles has been scrolled. */
    // Where the floating small picture (a call of just two pictures) has been dragged to, and how far it may go.
    private var floatX = 0f
    private var floatY = 0f
    // Likewise the whole call as a small picture over the full-screen chat.
    private var miniX = 0f
    private var miniY = 0f
    private var floatMinX = 0f
    private var floatMaxX = 0f
    private var floatMinY = 0f
    private var floatMaxY = 0f
    private var smallFrameX = 0f
    private var smallFrameY = 0f
    private lateinit var inputLock: InputLock
    /** The round controls in their upright, left-to-right order. */
    private lateinit var controlButtons: List<View>
    private var controlsHidden = false
    private val hideControls = Runnable { setControlsHidden(true) }
    private val hideStatus = Runnable { statusText.visibility = View.GONE }
    private lateinit var statusText: TextView
    private lateinit var viewerLinkText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView

    private val usbManager by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }
    private val prefs by lazy { getSharedPreferences("call", Context.MODE_PRIVATE) }

    private var phase = Phase.DISCONNECTED
    private var camera: CameraDevice? = null
    private var previewView: InstaCapturePlayerView? = null
    private var usbReceiverRegistered = false

    /** Sends the stitched picture; exists while a camera is connected. */
    private var publisher: WhipPublisher? = null
    private var previewParams: PreviewParams? = null
    private var sendResolution = resolutions[1]
    private var frameRateJob: Job? = null

    /** Automatic reconnects since video last flowed steadily. */
    private var stallReconnects = 0
    /** Set when a stall interrupted a call, so the call restarts once video is back. */
    private var resumeCallWhenReady = false

    /** Plays what viewers say, for the length of a call. */
    private var talkbackJob: Job? = null
    /** Connects the call, and connects it again after a drop. */
    private var callJob: Job? = null
    /** Waits out a short gap in the connection before reconnecting. */
    private var linkDownJob: Job? = null
    /** The sharp picture of the part being looked at is going out (see [SharpView]). */
    private var sharpSending = false

    /** The call's sharp picture, told at once where this phone turns the view (see SharpView.aim). */
    private var sharpView: SharpView? = null
    /** The current link to the media server has failed outright. */
    private var linkFailed = false
    private var microphoneAsked = false
    private var speakerphoneOn = false

    /** Kept here, not in the publisher, so they survive an automatic camera reconnect. */
    // Everyone starts muted with the camera off, and turns on what they want to share.
    private var microphoneMuted = true
    private var videoPaused = true

    /** "Turn sound off" in the 360 menu: the others are not played here. Each call starts with sound. */
    private var soundOff = false

    // region lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        deleteInstalledUpdates()

        previewContainer = findViewById(R.id.previewContainer)
        previewPlaceholder = findViewById(R.id.previewPlaceholder)
        serverInput = findViewById(R.id.serverInput)
        roomInput = findViewById(R.id.roomInput)
        resolutionSpinner = findViewById(R.id.resolutionSpinner)
        callButton = findViewById(R.id.callButton)
        muteButton = findViewById(R.id.muteButton)
        videoButton = findViewById(R.id.videoButton)
        settingsButton = findViewById(R.id.settingsButton)
        backButton = findViewById(R.id.backButton)
        roomsPanel = findViewById(R.id.roomsPanel)
        addRoomButton = findViewById(R.id.addRoomButton)
        roomTitle = findViewById<TextView>(R.id.roomTitle).apply {
            // A tap shows who is in the room's call just now, and offers to share the room's link.
            setOnClickListener {
                val room = roomInput.text.toString().trim()
                lifecycleScope.launch {
                    val names = askRooms(room, "who=1", CallKey.value)?.second?.optJSONObject("names")
                    val people = names?.keys()?.asSequence()?.map { names.optString(it) }?.filter { it.isNotEmpty() }?.toList()
                    val here = othersHere?.let { if (it.isEmpty()) "Only you are here.\n" else "Here now: you, " + it.joinToString(", ") + "\n" }.orEmpty()
                    val who = here + when {
                        people == null -> "Could not ask the server who is in the call."
                        people.isEmpty() -> "No one is in the call."
                        else -> "In the call:\n" + people.joinToString("\n") { "•  $it" }
                    }
                    val muted = RoomWatchService.isMuted(this@MainActivity, room)
                    appDialog(
                        roomTitleOf(room), who, emptyList(),
                        listOf(
                            getString(R.string.share_link) to { box -> box.dialog.dismiss(); shareRoomLink() },
                            (if (muted) "Turn notifications on" else "Turn notifications off") to { box ->
                                box.dialog.dismiss()
                                RoomWatchService.setMuted(this@MainActivity, room, !muted)
                                if (muted) askToNotify()
                                RoomWatchService.start(this@MainActivity)
                            },
                            "Ring everyone" to { box ->
                                box.dialog.dismiss()
                                lifecycleScope.launch {
                                    showNote(if (chat.ring(myName.ifBlank { "Someone" })) "Ringing everyone in the room…" else "Could not ring the room.")
                                }
                            },
                            "Sound output" to { box ->
                                box.dialog.dismiss()
                                pickSound()
                            },
                            "Search messages" to { box ->
                                box.dialog.dismiss()
                                askSearch()
                            },
                            "Save the chat to a file" to { box ->
                                box.dialog.dismiss()
                                val url = chatUrl()
                                if (url != null) lifecycleScope.launch {
                                    val saved = ChatFiles.saveChat(this@MainActivity, url, room)
                                    showNote(if (saved) "Saved chat-$room.txt to Downloads." else "The chat could not be saved.")
                                }
                            },
                            "Change the like button" to { box ->
                                box.dialog.dismiss()
                                chooseLike(room)
                            },
                        ),
                        stacked = true,
                    )
                }
            }
        }
        lowPowerButton = findViewById<ImageButton>(R.id.lowPowerButton).apply {
            backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setOnClickListener { lowPower.enter() }
        }
        setupPanel = findViewById(R.id.setupPanel)
        statusText = findViewById(R.id.statusText)
        viewerLinkText = findViewById(R.id.viewerLinkText)
        logText = findViewById(R.id.logText)
        logScroll = findViewById(R.id.logScroll)

        // Friends and family never need to type an address: the built-in one is used unless the
        // settings panel has been used to change it.
        serverInput.setText(prefs.getString("server", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER)
        roomInput.setText(prefs.getString("room", "x6"))

        // The call password, asked for by the public address. The app starts with the server's own.
        val passwordInput = findViewById<EditText>(R.id.passwordInput)
        CallKey.value = prefs.getString("password", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.CALL_PASSWORD
        passwordInput.setText(CallKey.value)
        // How earlier runs of the app ended, if badly, is told to the server now that it can be reached.
        lifecycleScope.launch(Dispatchers.IO) {
            delay(4000)
            val server = prefs.getString("server", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER
            val room = prefs.getString("room", "x6").orEmpty()
            if (server.matches(Regex("[A-Za-z0-9.-]+")) && room.matches(Regex("[A-Za-z0-9_-]+"))) {
                CrashReports.send(this@MainActivity, CallAddress.site(server), room)
            }
        }
        passwordInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: android.text.Editable?) {
                CallKey.value = text?.toString()?.trim().orEmpty()
                prefs.edit().putString("password", CallKey.value).apply()
            }
        })
        resolutionSpinner.adapter =
            object : ArrayAdapter<Resolution>(resolutionSpinner.context, R.layout.settings_spinner_item, resolutions) {
                // Closed, it says what it is; the list itself shows just the sizes.
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply { text = "360 Size: ${getItem(position)}" } // (shortened: it shares its row with the picture)
            }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        resolutionSpinner.setSelection(prefs.getInt("resolution", 1).coerceIn(0, resolutions.lastIndex))
        // Kept as soon as it is chosen (it used to be kept only when a call with the camera was
        // started, so a choice made in settings was gone the next time the app opened).
        resolutionSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putInt("resolution", position).apply()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        selfFeed = findViewById(R.id.selfFeed)
        selfFeed.around = true // the 360 picture, shown as the people watching see it
        val feedLayer = findViewById<FrameLayout>(R.id.root)
        remoteFeeds = List(PLACES) {
            FeedView(this).also { feed ->
                feed.visibility = View.GONE
                feedLayer.addView(feed, feedLayer.indexOfChild(selfFeed))
                makeSmallFrameBehaviour(feed)
            }
        }
        // Someone in the call with sound only still gets a tile: the first letter of their name
        // on a colour, or a person while the name is not known. The colour goes with their place,
        // so two people with the same letter never share one.
        remoteAvatars = List(PLACES) { index ->
            TextView(this).also { avatar ->
                avatar.gravity = Gravity.CENTER
                avatar.setTextColor(Color.WHITE)
                avatar.textSize = 34f
                avatar.typeface = android.graphics.Typeface.DEFAULT_BOLD
                avatar.setBackgroundColor(PLACE_COLORS[index % PLACE_COLORS.size])
                avatar.visibility = View.GONE
                feedLayer.addView(avatar, feedLayer.indexOfChild(selfFeed))
                makeSmallFrameBehaviour(avatar)
            }
        }
        topBar = findViewById(R.id.topBar)
        controlBar = findViewById(R.id.controlBar)
        makeSmallFrameBehaviour(selfFeed)
        showPlaceNames(emptyMap())

        inputLock = InputLock(this, findViewById(R.id.lockHint)) { locked ->
            if (locked) {
                showSetup(false)
                topBar.removeCallbacks(hideControls)
                setControlsHidden(true)
            } else {
                showControls()
            }
        }
        lockButton = findViewById<ImageButton>(R.id.lockButton).apply {
            backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setOnClickListener { inputLock.lock() }
        }
        // The screen's edges, and the keyboard when it is up, are kept clear of everything here.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(feedLayer) { view, insets ->
            val keepClear = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout() or
                    androidx.core.view.WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(keepClear.left, keepClear.top, keepClear.right, keepClear.bottom)
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }

        nameInput = findViewById(R.id.nameInput)
        chatButton = findViewById(R.id.chatButton)
        answerFrom(intent) // opened by the Answer button of a ringing notification
        // The green bar over the chat while a call is going on in the room (the server counts
        // who is in it, see handleWho in server/serve-viewer.js). A tap joins with voice.
        val callBar = findViewById<TextView>(R.id.callBar)
        callBar.setOnClickListener { if (chatOverCall) setChatOverCall(false) else joinCall(voice = true, video = false) }
        lifecycleScope.launch {
            while (true) {
                var live = 0
                var around: List<String>? = null
                val server = serverInput.text.toString().trim()
                val room = roomInput.text.toString().trim()
                if (outsideCall() && CallApplication.onScreen && server.matches(Regex("[A-Za-z0-9.-]+")) && room.matches(Regex("[A-Za-z0-9_-]+"))) {
                    // (Saying "at" tells the server this chat screen is open, so the others see
                    // who is here; "around" is who else is.)
                    val me = java.net.URLEncoder.encode(nameInput.text.toString().trim().take(40), "UTF-8")
                    val heard = withContext(Dispatchers.IO) {
                        runCatching {
                            val connection = java.net.URL("${CallAddress.site(server)}/chat/$room?who=1&at=host-${Device.by(this@MainActivity)}&as=$me").openConnection() as java.net.HttpURLConnection
                            connection.connectTimeout = 5000
                            connection.readTimeout = 5000
                            CallKey.sign(connection)
                            try {
                                org.json.JSONObject(connection.inputStream.bufferedReader().readText())
                            } finally {
                                connection.disconnect()
                            }
                        }.getOrNull()
                    }
                    live = heard?.optInt("live") ?: 0
                    around = heard?.optJSONArray("around")?.let { list -> List(list.length()) { list.optString(it) } }
                }
                othersHere = around
                showWhoHere()
                callLive = live
                showCallBar()
                delay(4000)
            }
        }
        chatPanel = findViewById(R.id.chatPanel)
        chatMessages = findViewById(R.id.chatMessages)
        chatScroll = findViewById(R.id.chatScroll)
        chat.deviceKey = Device.key(this)
        val chatLatest = findViewById<View>(R.id.chatLatest)
        chatLatest.setOnClickListener { chatScroll.fullScroll(View.FOCUS_DOWN) }
        chatScroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (scrollY < 600) loadOlderChat()
            // (Back at the newest message, the "latest" button has nothing left to offer.)
            if (chatMessages.height - scrollY - chatScroll.height < 160 * resources.displayMetrics.density) chatLatest.visibility = View.GONE
        }
        chatInput = findViewById(R.id.chatInput)
        chatPanel.isClickable = true // so that touches on it do not reach the picture underneath
        chatEmpty = findViewById(R.id.chatEmpty)
        findViewById<View>(R.id.chatAttach).setOnClickListener { pickChatFile.launch("*/*") }
        findViewById<View>(R.id.chatCamera).setOnClickListener {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) takeChatPhoto()
            else cameraForPhotoRequest.launch(Manifest.permission.CAMERA)
        }
        // The microphone is held to record a voice message: let go to send it, slide off to throw it away.
        val chatVoice = findViewById<ImageButton>(R.id.chatVoice)
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        chatVoice.setOnTouchListener { button, event ->
            fun stop(send: Boolean) {
                button.backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
                if (!VoiceNotes.recording) return
                if (!send) { VoiceNotes.cancel(); showNote("Recording thrown away."); return }
                val recorded = VoiceNotes.stop()
                val url = chatUrl()
                if (recorded == null || url == null) { showNote("Hold the microphone to record a voice message."); return }
                showNote("Sending the voice message…")
                lifecycleScope.launch {
                    val sent = ChatFiles.sendVoice(this@MainActivity, url, myName, recorded.first, recorded.second)
                    showNote(if (sent) "Voice message sent." else "The voice message could not be sent.")
                }
            }
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> when {
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 0)
                        showNote("Allow the microphone, then hold the button again.")
                    }
                    VoiceNotes.start(this) -> {
                        button.backgroundTintList = ColorStateList.valueOf(Color.rgb(0xE5, 0x48, 0x4D))
                        showNote("Recording… let go to send, slide away to cancel.")
                    }
                    else -> showNote("The microphone is busy, so nothing can be recorded just now.")
                }
                android.view.MotionEvent.ACTION_MOVE ->
                    if (event.x < -button.width || event.x > button.width * 2 || event.y < -button.height * 2) stop(send = false)
                android.view.MotionEvent.ACTION_UP -> stop(send = true)
                android.view.MotionEvent.ACTION_CANCEL -> stop(send = false)
            }
            true
        }
        // Attach, camera and voice are put away behind an arrow, to leave the row to the message
        // field; a tap on the arrow brings them out, and another puts them away again.
        val chatMore = findViewById<ImageButton>(R.id.chatMore)
        chatMore.setOnClickListener {
            val extras = listOf<View>(findViewById(R.id.chatAttach), findViewById(R.id.chatCamera), chatVoice)
            val open = extras.first().visibility != View.VISIBLE
            extras.forEach { it.visibility = if (open) View.VISIBLE else View.GONE }
            chatMore.rotation = if (open) 180f else 0f
            chatMore.contentDescription = getString(if (open) R.string.chat_less else R.string.chat_more)
        }
        // A tap in the message box puts them away again by itself: the box is wanted now, at its full width.
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        fun foldChatExtras() { if (findViewById<View>(R.id.chatAttach).visibility == View.VISIBLE) chatMore.performClick() }
        chatInput.setOnTouchListener { _, event -> if (event.action == android.view.MotionEvent.ACTION_DOWN) foldChatExtras(); false }
        chatInput.setOnFocusChangeListener { _, focused -> if (focused) foldChatExtras() }
        for (id in intArrayOf(R.id.chatClose, R.id.chatMore, R.id.chatSend, R.id.chatAttach, R.id.chatCamera, R.id.chatVoice)) {
            findViewById<ImageButton>(id).apply {
                // (The close button sits over the messages, so it is fainter than the rest.)
                backgroundTintList = ColorStateList.valueOf(if (id == R.id.chatClose) Color.argb(0x1F, 0xFF, 0xFF, 0xFF) else COLOR_CONTROL)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            }
        }
        // (Outside a call there is no chat button: the chat and its text field are simply on screen.)
        chatButton.setOnClickListener { showChat(true) }
        findViewById<View>(R.id.chatClose).setOnClickListener { showChat(false) }
        // One button does two jobs: a thumbs-up "like" while nothing is typed, Send once there is text.
        val sendButton = findViewById<ImageButton>(R.id.chatSend)
        fun showSendOrLike() {
            val typed = chatInput.text.isNotBlank()
            if (typed) sendButton.setImageResource(R.drawable.ic_send)
            else sendButton.setImageResource(LikeIcons.resource(likeNow()))
            // The like keeps its own colour; the send arrow is white like the other buttons.
            sendButton.imageTintList = if (typed) ColorStateList.valueOf(Color.WHITE) else null
            sendButton.contentDescription = getString(if (typed) R.string.chat_send else R.string.chat_like)
        }
        chatInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { showSendOrLike(); tellTyping() }
        })
        showSendOrLike()
        refreshLikeButton = { showSendOrLike() }
        sendButton.setOnClickListener { if (chatInput.text.isBlank()) sendChat(likeNow()) else sendChat() }
        // Holding the like makes it grow; letting go sends it at that size. Held on at the largest
        // size it shakes for a moment and then pops, and nothing is sent.
        likePreview = android.widget.ImageView(this).apply { visibility = View.GONE }
        // (It is put into the chat itself while held, at the end on this phone's side: where the
        // sent like will be. See startLikeGrowing.)
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        val holdToGrow = View.OnTouchListener { view, event ->
            if (chatInput.text.isNotBlank()) return@OnTouchListener false // it is the Send button just now
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { view.isPressed = true; startLikeGrowing() }
                android.view.MotionEvent.ACTION_UP -> { view.isPressed = false; stopLikeGrowing(send = true) }
                android.view.MotionEvent.ACTION_CANCEL -> { view.isPressed = false; stopLikeGrowing(send = false) }
            }
            true
        }
        sendButton.setOnTouchListener(holdToGrow)
        chatInput.setOnEditorActionListener { _, _, _ -> sendChat(); true }
        onBackPressedDispatcher.addCallback(this, backToRooms) // first, so the two below come before it
        onBackPressedDispatcher.addCallback(this, closeChatOnBack)
        onBackPressedDispatcher.addCallback(this, leaveChatOnBack)
        onBackPressedDispatcher.addCallback(this, closeSetupOnBack)
        setupScrim.setOnClickListener { showSetup(false) }
        setupPanel.clipToOutline = true // what scrolls inside the card stays inside its rounded corners
        styleChatButton()

        myName = prefs.getString("name", "").orEmpty()
        nameInput.setText(myName)
        nameInput.setOnEditorActionListener { _, _, _ -> applyName(); false }
        nameInput.setOnFocusChangeListener { _, focused -> if (!focused) applyName() }
        // Asked once; after that the saved name is used (it can be changed in the settings).
        if (myName.isBlank()) askForName()
        if (savedInstanceState == null) lifecycleScope.launch { offerUpdate() }

        // Notifications about the room while the app is in the background; the switch mutes it.
        notifySwitch = findViewById(R.id.notifySwitch)
        syncNotifySwitch()
        notifySwitch.setOnCheckedChangeListener { _, on ->
            RoomWatchService.setMuted(this, roomInput.text.toString().trim(), !on)
            if (on) askToNotify()
            RoomWatchService.start(this)
        }
        if (notifySwitch.isChecked && savedInstanceState == null) askToNotify()
        RoomWatchService.start(this)
        startChat()

        // The list of rooms. The room and its password are chosen there, not in the settings card.
        backButton.backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
        backButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
        backButton.setOnClickListener { if (outsideCall()) showRooms(true) else setChatOverCall(true) }
        // Opened from its icon, the app starts on the list of rooms; with only one room there is
        // nothing to choose, so it starts in that room. (Opened to answer a call, it goes there.)
        if (savedInstanceState == null && intent?.action == Intent.ACTION_MAIN && savedRooms().size != 1) {
            window.decorView.post { showRooms(true) }
        }
        roomInput.visibility = View.GONE
        passwordInput.visibility = View.GONE
        // Phone to phone: on Wi-Fi a host can be found by its QR code with no server; anywhere,
        // by a typed code that the server in the settings passes on.
        findViewById<View>(R.id.hostRoomButton).setOnClickListener {
            // With the 360 camera plugged in, hosting can also be a baby cam from that camera.
            if (findCameraUsbDevice() == null) startActivity(DirectCallActivity.host(this))
            else appDialog(
                "Host", null, emptyList(),
                listOf(
                    "Baby cam with the 360 camera" to { box: AppDialog -> box.dialog.dismiss(); startBabyCam() },
                    "Call with this phone's camera" to { box: AppDialog -> box.dialog.dismiss(); startActivity(DirectCallActivity.host(this)) },
                ),
                stacked = true,
            )
        }
        findViewById<View>(R.id.scanHostButton).setOnClickListener { askHostCode() }
        // The plus at the top right of the list: join a room, or create one.
        addRoomButton.apply {
            backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setOnClickListener { onAddRoom() }
        }
        // The room this phone was already in is the first on the list.
        roomInput.text.toString().trim().let { current ->
            // (Not with an account signed in: its list is the rooms the account may open.)
            // (Nor a room the server has since refused this phone: see checkServerNetwork.)
            val gone = current in prefs.getStringSet("gone_rooms", emptySet()).orEmpty()
            if (current.isNotEmpty() && accountKey().isEmpty() && !gone && savedRooms().none { it.name == current }) rememberRoom(current, CallKey.value)
        }

        controlButtons = listOf(muteButton, videoButton, chatButton, callButton)
        arrangeControls()

        settingsButton.setOnClickListener { showSetup(setupPanel.visibility != View.VISIBLE) }
        shareButton = findViewById(R.id.shareButton)
        shareButton.setOnClickListener { shareRoomLink() }
        // The disc is white until tinted; untinted, the white icon cannot be seen on it.
        shareButton.backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
        shareButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
        aimMarker = findViewById(R.id.aimMarker)
        aimButton = findViewById(R.id.aimButton)
        aimButton.backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
        aimButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
        // One button for the 360 view: its ring is crossed out while the view is locked, and a tap
        // opens the menu with the lock, the saved viewpoints and following movement.
        aimButton.contentDescription = "Lock the view or the screen, viewpoints, follow movement, low-power mode"
        aimButton.setOnClickListener { showViewpoints() }
        spotsButton = findViewById(R.id.spotsButton)
        spotsButton.backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
        spotsButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
        spotsButton.setOnClickListener { showViewpoints() }
        callButton.setOnClickListener {
            when (phase) {
                // Outside a call the green call button joins with voice only.
                Phase.DISCONNECTED, Phase.READY -> joinCall(voice = true, video = false)
                Phase.STARTING_CALL, Phase.IN_CALL -> {
                    resumeCallWhenReady = false
                    endCall("Call ended")
                }
                else -> Unit
            }
        }
        muteButton.setOnClickListener {
            microphoneMuted = !microphoneMuted
            applyCallToggles()
            log(if (microphoneMuted) "Microphone muted" else "Microphone on")
        }
        videoButton.setOnClickListener {
            // Outside a call the green camera joins with voice and video; in one it turns video on and off.
            if (outsideCall()) {
                if (phase == Phase.DISCONNECTED || phase == Phase.READY) joinCall(voice = true, video = true)
                return@setOnClickListener
            }
            videoPaused = !videoPaused
            applyCallToggles()
            log(if (videoPaused) "Video off; the call carries sound only" else "Video on")
        }
        showForPhase()

        showSetup(false)
        render("")
    }

    /** Reads and remembers the server address and room name, or explains what is missing. */
    private fun readServerAndRoom(): Pair<String, String>? {
        // Accept a pasted address such as "http://192.168.1.50:8080/" and keep just the host;
        // the app adds the right port for sending and for watching itself.
        val server = serverInput.text.toString().trim()
            .substringAfter("://")
            .substringBefore('/')
            .substringBefore(':')
        if (server != serverInput.text.toString()) serverInput.setText(server)
        val room = roomInput.text.toString().trim()
        val valid = server.matches(Regex("[A-Za-z0-9.-]+")) && room.matches(Regex("[A-Za-z0-9_-]+"))
        if (!valid) showSetup(true)
        if (server.isEmpty() || room.isEmpty()) {
            render("Enter the server address and a room name first.")
            return null
        }
        if (!server.matches(Regex("[A-Za-z0-9.-]+"))) {
            render("Server address should be a host name or IP address only, like 192.168.1.50.")
            return null
        }
        if (!room.matches(Regex("[A-Za-z0-9_-]+"))) {
            render("Room name can only use letters, digits, - and _.")
            return null
        }
        prefs.edit()
            .putString("server", server)
            .putString("room", room)
            .putInt("resolution", resolutionSpinner.selectedItemPosition)
            .apply()
        syncNotifySwitch()
        RoomWatchService.start(this)
        return server to room
    }

    // region chat and names

    /** Where this room's chat is relayed, or null while the settings do not name a server and room. */
    private fun chatUrl(): String? {
        val server = serverInput.text.toString().trim()
        val room = roomInput.text.toString().trim()
        if (!server.matches(Regex("[A-Za-z0-9.-]+")) || !room.matches(Regex("[A-Za-z0-9_-]+"))) return null
        return "${CallAddress.site(server)}/chat/$room"
    }

    /** First start: everyone in a call is known by a name, so one is asked for before anything else. */
    private fun askForName() {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            setHint(R.string.name_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
            filters = arrayOf(android.text.InputFilter.LengthFilter(40))
            // Sideways, keep the question on screen instead of a full-screen typing box.
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSingleLine()
            setText(myName)
            setSelectAllOnFocus(true)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.name_title)
            .setMessage(R.string.name_explain)
            .setView(FrameLayout(this).apply { setPadding(pad, 0, pad, 0); addView(input) })
            .setCancelable(false)
            .setPositiveButton(R.string.name_save, null)
            .create()
        dialog.setOnShowListener {
            // Saving closes the question only once there is a name to save.
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.isNotBlank()) {
                    nameInput.setText(input.text.toString())
                    applyName()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    /** Takes on the name typed into the settings, and tells the chat when it replaces an older one. */
    private fun applyName() {
        val typed = nameInput.text.toString().trim()
        if (typed.isEmpty()) {
            nameInput.setText(myName)
            return
        }
        if (typed == myName) return
        val before = myName
        myName = typed
        prefs.edit().putString("name", typed).apply()
        if (before.isNotEmpty()) {
            lifecycleScope.launch { chat.send(typed, "$before is now called $typed", info = true) }
        }
    }

    private fun showChat(show: Boolean) {
        if (chatFillsScreen) return // outside a call the chat is simply there
        chatPanel.visibility = if (show) View.VISIBLE else View.GONE
        closeChatOnBack.isEnabled = show
        if (show) {
            showSetup(false)
            chatUnread = 0
            styleChatButton()
            // The chat takes the place of the round controls until it is closed.
            topBar.removeCallbacks(hideControls)
            setControlsHidden(true)
            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        } else {
            chatInput.clearFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(chatInput.windowToken, 0)
            showControls()
        }
    }

    private fun startLikeGrowing() {
        likeHeld = true
        likeSize = 1f
        likePreview.setImageResource(LikeIcons.resource(likeNow()))
        likePreview.visibility = View.VISIBLE
        // It grows in the chat where it will be once sent: last, on this phone's side. It grows
        // by its real size, so the messages above move up to make room, as they will for the like.
        (likePreview.parent as? android.view.ViewGroup)?.removeView(likePreview)
        val wrap = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        chatMessages.addView(likePreview, android.widget.LinearLayout.LayoutParams(likePx(1f), likePx(1f)).apply {
            gravity = Gravity.END
            topMargin = (3 * resources.displayMetrics.density).toInt()
        })
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        likeGrowth = android.animation.ValueAnimator.ofFloat(1f, LIKE_MAX_SIZE).apply {
            duration = LIKE_GROW_MS
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                likeSize = it.animatedValue as Float
                likePreview.layoutParams = likePreview.layoutParams.apply {
                    width = likePx(likeSize)
                    height = likePx(likeSize)
                }
                chatScroll.post { chatScroll.scrollTo(0, chatMessages.height) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (likeHeld) shakeLikeThenPop()
                }
            })
            start()
        }
    }

    /** Still held at full size: the like shakes for a moment, then pops and nothing is sent. */
    private fun shakeLikeThenPop() {
        likeGrowth = android.animation.ValueAnimator.ofFloat(0f, -10f, 10f, -10f, 10f, -10f, 10f, -10f, 10f, 0f).apply {
            duration = LIKE_SHAKE_MS
            addUpdateListener { likePreview.rotation = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!likeHeld) return // let go during the shake, so it was sent
                    likeHeld = false
                    likePreview.rotation = 0f
                    chatMessages.removeView(likePreview)
                    playPop()
                }
            })
            start()
        }
    }

    private fun stopLikeGrowing(send: Boolean) {
        if (!likeHeld) return // it already popped
        likeHeld = false
        val size = likeSize
        likeGrowth?.cancel()
        likePreview.rotation = 0f
        chatMessages.removeView(likePreview)
        if (send) sendChat(likeNow(), size)
    }

    /** A short "pop", made here so that no sound file is needed. */
    private fun playPop() {
        // A quick slide down in pitch that dies away is what makes it a pop.
        playSound(90) { t -> 900.0 - 650.0 * t }
    }

    /** A soft two-note "ping" for a new chat message. */
    private fun playPing() {
        playSound(260, loudness = 0.35) { t -> if (t < 0.35) 880.0 else 1320.0 }
    }

    /** Plays a short tone that dies away; [pitch] gives its frequency from start (0) to end (1). */
    private fun playSound(milliseconds: Int, loudness: Double = 0.6, pitch: (Double) -> Double) {
        runCatching {
            val rate = 44100
            val count = rate * milliseconds / 1000
            val samples = ShortArray(count)
            var phase = 0.0
            for (i in 0 until count) {
                val t = i.toDouble() / count
                phase += 2 * Math.PI * pitch(t) / rate
                samples[i] = (Math.sin(phase) * Math.exp(-5 * t) * loudness * Short.MAX_VALUE).toInt().toShort()
            }
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(count * 2)
                .build()
            track.write(samples, 0, count)
            track.play()
            chatPanel.postDelayed({ track.release() }, 600)
        }
    }

    /**
     * Sends what was typed, or [ready] (the like, at [size]) without touching what is being typed.
     */
    private fun sendChat(ready: String? = null, size: Float = 1f) {
        val text = ready ?: chatInput.text.toString().trim()
        if (text.isEmpty()) return
        val changing = editing
        if (ready == null && changing != null) {
            // The words of one's own message, changed: they go in its place rather than as a new one.
            chatInput.setText("")
            setReply(null)
            lifecycleScope.launch {
                if (!chat.edit(changing.id, myName.ifBlank { "Someone" }, text)) showNote("The message could not be changed.")
            }
            return
        }
        if (ready == null) chatInput.setText("")
        val answering = replyingTo
        setReply(null)
        lifecycleScope.launch {
            if (!chat.send(myName.ifBlank { "Someone" }, text, size = size, replyTo = answering?.id ?: 0)) {
                if (replyingTo == null) setReply(answering)
                // Give the words back so they are not lost.
                if (ready == null && chatInput.text.isEmpty()) chatInput.setText(text)
                showNote("Message not sent: the server could not be reached.")
            }
        }
    }

    private fun onChatMessages(messages: List<ChatClient.Message>, fresh: Boolean) {
        if (fresh) {
            chatMessages.removeViews(1, chatMessages.childCount - 1) // everything but the "no messages" line
            shownMessages.clear()
            lastChatName = null
            lastChatTime = 0
            chatTopStamp = null
            firstChatId = messages.firstOrNull()?.id ?: 0L
            readSent = 0
        }
        // Where this person had read to the last time: a line above the first message since then.
        val readBefore = if (fresh) prefs.getLong("read_" + roomInput.text.toString().trim(), 0L) else 0L
        var newLine: View? = null
        val atEnd = chatMessages.height - chatScroll.scrollY - chatScroll.height < 160 * resources.displayMetrics.density
        messages.forEach {
            if (readBefore > 0 && newLine == null && it.id > readBefore && !it.info && !isMine(it)) {
                newLine = TextView(this).apply {
                    text = "New messages"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(Color.rgb(0xFF, 0x9C, 0x94))
                }
                chatMessages.addView(newLine, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (10 * resources.displayMetrics.density).toInt()
                })
                lastChatName = null
            }
            addChatBubble(it)
        }
        messages.lastOrNull()?.let { lastShownId = it.id }
        chatEmpty.visibility = if (chatMessages.childCount > 1) View.GONE else View.VISIBLE
        val latest = findViewById<View>(R.id.chatLatest)
        val startAt = newLine
        when {
            // A room opened with unread messages starts at the "New messages" line.
            startAt != null -> chatScroll.post { chatScroll.scrollTo(0, startAt.top) }
            // Someone reading further back is left where they are; the button takes them down.
            fresh || atEnd || messages.any { isMine(it) } -> chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            else -> latest.visibility = View.VISIBLE
        }
        markRead()

        // While the chat is closed, say that someone wrote: the button lights up and stays on show.
        // A new message pings for everyone in the call, whoever wrote it.
        if (!fresh && messages.any { !it.info }) playPing()
        if (!fresh) messages.lastOrNull { it.ring && !isMine(it) }?.let { incomingRing(it) }
        val fromOthers = messages.filter { !it.info && !isMine(it) }
        if (!fresh && fromOthers.isNotEmpty() && chatPanel.visibility != View.VISIBLE) {
            chatUnread += fromOthers.size
            styleChatButton()
            if (!inputLock.locked) {
                chatButton.animate().cancel()
                chatButton.visibility = View.VISIBLE
                chatButton.alpha = 1f
            }
            fromOthers.last().let { showNote("${it.name}: ${it.text}") }
        }
    }

    /**
     * One message as a rounded bubble: this person's own on the right in blue, other people's on
     * the left in grey under their name. Lines the app wrote itself, such as a change of name,
     * are plain small text in the middle.
     */
    /** Sends a picked file or a photo just taken to the room's chat. */
    private fun sendChatFile(uri: android.net.Uri) {
        val url = chatUrl() ?: return
        render("Sending…")
        lifecycleScope.launch {
            render(
                when (ChatFiles.send(this@MainActivity, url, myName, uri)) {
                    ChatFiles.Sent.OK -> ""
                    ChatFiles.Sent.TOO_BIG -> "That file is too big (the limit is 100 MB)."
                    ChatFiles.Sent.FAILED -> "The file could not be sent."
                },
            )
        }
    }

    /** The chat's paperclip: the phone's own picker, then the chosen file goes to the room's chat. */
    private val pickChatFile =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) sendChatFile(uri) }

    /**
     * The chat's camera button opens the app's own camera (CameraActivity): a tap there takes a
     * photo, a hold records a short video, and what was taken is sent straight away.
     */
    private val chatCamera =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val taken = result.data?.data
            if (result.resultCode == RESULT_OK && taken != null) sendChatFile(taken)
        }
    private val cameraForPhotoRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) takeChatPhoto() else render("The camera is not allowed, so no photo can be taken.")
        }

    private fun takeChatPhoto() = chatCamera.launch(Intent(this, CameraActivity::class.java))

    /** A tap on a file or picture in the chat saves it to the phone's Downloads. */
    private fun saveChatFile(message: ChatClient.Message) {
        val url = chatUrl() ?: return
        lifecycleScope.launch {
            val saved = ChatFiles.saveToDownloads(this@MainActivity, url, message.fileId, message.fileName, message.fileType)
            android.widget.Toast.makeText(
                this@MainActivity,
                if (saved) "Saved ${message.fileName} to Downloads" else "Could not get that file",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun addChatBubble(message: ChatClient.Message) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val wrap = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        val mine = isMine(message)
        val faint = Color.argb(0xB3, 0xFF, 0xFF, 0xFF)
        val picture = message.fileId.isNotEmpty() && ChatFiles.isPicture(message.fileType)

        // The time stands in the middle above a message that comes a while after the one before.
        if (message.time > 0 && message.time - lastChatTime > STAMP_GAP_MS) {
            val stamp = chatStamp(message.time)
            // (The very first one is remembered: older messages loaded above it may make it needless.)
            if (lastChatTime == 0L) { chatTopStamp = stamp; chatTopTime = message.time }
            addToChat(stamp, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
                bottomMargin = dp(4)
            })
            lastChatName = null
        }
        if (message.time > 0) lastChatTime = message.time
        if (!message.info && !mine && message.name != lastChatName) {
            val who = TextView(this).apply {
                text = message.name
                textSize = 12f
                setTextColor(faint)
                gravity = Gravity.CENTER_VERTICAL
            }
            // (With their picture, if their phone or browser has set one.)
            val url = chatUrl()
            if (message.by.isNotEmpty() && url != null) lifecycleScope.launch {
                val face = ChatFiles.avatar(url, message.by) ?: return@launch
                val round = androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(resources, face).apply {
                    isCircular = true
                    setBounds(0, 0, dp(18), dp(18))
                }
                who.setCompoundDrawables(round, null, null, null)
                who.compoundDrawablePadding = dp(5)
            }
            addToChat(who, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply {
                topMargin = dp(8)
                marginStart = dp(14)
            })
        }
        addToChat(messageView(message), android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, wrap))
        lastChatName = if (message.info) null else message.name
        if (message.info && !message.deleted && message.text.isNotEmpty()) {
            noticeWords[message.id] = message.text
            tidyComings()
        }
    }

    // "Ben joined the room", "Ben left the room", "Ben is back in the room": with no times shown
    // beside them, only each person's latest one says anything, so the earlier ones are hidden.
    // The same goes for the other small notices: a person's name changes ("Ben is now called
    // Benny", followed through, so that Benny's later notices count as Ben's), and any notice
    // that says the same again.
    private val noticeWords = HashMap<Long, String>() // the id of each small notice -> its words

    private fun tidyComings() {
        val lines = (0 until chatMessages.childCount).map { chatMessages.getChildAt(it) }.filter { noticeWords.containsKey(it.tag as? Long) }
        val first = HashMap<String, String>() // a name -> the name that person first had here
        fun who(name: String) = first[name] ?: name
        val kinds = lines.map { line ->
            val text = noticeWords.getValue(line.tag as Long)
            val coming = COMINGS.firstOrNull { text.endsWith(" $it") }
            val recording = RECORDINGS.firstOrNull { text.endsWith(" $it") }
            val renamed = text.indexOf(RENAMED)
            when {
                coming != null -> "come " + who(text.removeSuffix(" $coming"))
                renamed > 0 -> {
                    val before = who(text.substring(0, renamed))
                    first[text.substring(renamed + RENAMED.length)] = before
                    "name $before"
                }
                recording != null -> "record " + who(text.removeSuffix(" $recording"))
                else -> "same $text"
            }
        }
        val latest = HashSet<String>()
        for (index in lines.indices.reversed()) lines[index].visibility = if (latest.add(kinds[index])) View.VISIBLE else View.GONE
    }

    // Scrolling back. A room opens with its latest messages; nearing the top of them fetches the
    // batch before, and puts it in above without moving what is on screen.
    private var chatInsertAt = -1          // where addToChat puts views: -1 the end, else this place (older messages going in)
    private var chatTopStamp: View? = null // the time stamp above the oldest message shown…
    private var chatTopTime = 0L           // …and when that message was sent
    private var firstChatId = 0L           // the oldest message shown; 0 if none
    private var olderChatLeft = false      // the server has messages older than those shown
    private var olderChatLoading = false

    private fun addToChat(view: View, params: android.widget.LinearLayout.LayoutParams) {
        if (chatInsertAt < 0) chatMessages.addView(view, params) else chatMessages.addView(view, chatInsertAt++, params)
    }

    private fun loadOlderChat(then: (added: Boolean) -> Unit = {}) {
        if (!olderChatLeft || olderChatLoading || firstChatId == 0L) return
        olderChatLoading = true
        val url = chatUrl()
        lifecycleScope.launch {
            val older = chat.older(firstChatId)
            olderChatLoading = false
            // (Nothing is done with an answer for a room that has since been left.)
            if (older == null || url != chatUrl()) return@launch
            val batch = older.messages
            if (batch.isNotEmpty()) {
                // Draw the batch on its own, as if it were a chat that ends where the shown one starts.
                val keptName = lastChatName
                val keptTime = lastChatTime
                val keptStamp = chatTopStamp
                val keptTopTime = chatTopTime
                lastChatName = null
                lastChatTime = 0
                chatTopStamp = null
                chatInsertAt = 1 // after the "no messages" line
                val heightBefore = chatMessages.height
                batch.forEach { addChatBubble(it) }
                chatInsertAt = -1
                // The stamp that stood at the top is only wanted if an hour really passed before it.
                if (keptStamp != null && lastChatTime > 0 && keptTopTime - lastChatTime <= STAMP_GAP_MS) chatMessages.removeView(keptStamp)
                if (chatTopStamp == null) { chatTopStamp = keptStamp; chatTopTime = keptTopTime }
                lastChatName = keptName
                lastChatTime = keptTime
                firstChatId = batch.first().id
                // Keep what was on screen where it was, now that there is more above it.
                chatMessages.post { chatScroll.scrollBy(0, chatMessages.height - heightBefore) }
            }
            olderChatLeft = older.more && batch.isNotEmpty()
            then(batch.isNotEmpty())
        }
    }

    /**
     * Scrolls the chat to the message with this id and makes it blink once. One that is further
     * back than what is shown is loaded first, a batch at a time.
     */
    private fun jumpToMessage(id: Long, tries: Int = 100) {
        if (id <= 0) return
        val found = (0 until chatMessages.childCount).map { chatMessages.getChildAt(it) }.firstOrNull { it.tag == id }
        if (found != null) {
            chatScroll.post {
                chatScroll.smoothScrollTo(0, (found.top - chatScroll.height / 3).coerceAtLeast(0))
                found.alpha = 0.25f
                found.animate().alpha(1f).setStartDelay(250).setDuration(700).start()
            }
            return
        }
        if (tries > 0 && olderChatLeft && id < firstChatId) loadOlderChat { added ->
            if (added) chatMessages.post { jumpToMessage(id, tries - 1) }
        } else showNote("That message is no longer kept.")
    }

    /** A message that changed after it was shown (a reaction, a deletion) is drawn again in its place. */
    private fun onChatEdits(edits: List<ChatClient.Message>) {
        for (edit in edits) {
            val index = (0 until chatMessages.childCount).firstOrNull { chatMessages.getChildAt(it).tag == edit.id } ?: continue
            val params = chatMessages.getChildAt(index).layoutParams
            chatMessages.removeViewAt(index)
            chatMessages.addView(messageView(edit), index, params)
        }
    }

    /**
     * One message as it stands in the chat: its bubble, with the reactions given to it in a small
     * pill underneath. A tap on a plain message shows when it was sent; a long press opens its
     * menu (the reactions, and Delete on one's own).
     */
    private fun messageView(message: ChatClient.Message): View {
        shownMessages[message.id] = message
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val wrap = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        val mine = isMine(message)
        val faint = Color.argb(0xB3, 0xFF, 0xFF, 0xFF)
        val picture = message.fileId.isNotEmpty() && ChatFiles.isPicture(message.fileType)
        val side = when {
            message.info -> Gravity.CENTER_HORIZONTAL
            mine -> Gravity.END
            else -> Gravity.START
        }
        val holder = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            tag = message.id
        }
        if (message.info) infoIds.add(message.id)
        // A like stands on its own without a bubble, as large as it was held to, and is shown as
        // the app's own drawing of it.
        val like = !message.info && !message.deleted && message.fileId.isEmpty() && message.text in LIKES
        val bubble: View = if (message.deleted) {
            TextView(this).apply {
                text = if (mine) "You deleted a message" else "${message.name} deleted a message"
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.ITALIC)
                setTextColor(Color.argb(0x99, 0xFF, 0xFF, 0xFF))
                setBackgroundResource(R.drawable.bubble_deleted)
                setPadding(dp(14), dp(6), dp(14), dp(6))
            }
        } else if (like) {
            android.widget.ImageView(this).apply {
                setImageResource(LikeIcons.resource(message.text))
                contentDescription = LIKE_NAMES[LIKES.indexOf(message.text)]
            }
        } else if (picture) {
            // A picture shows in the chat itself, once fetched; its name stands in until then.
            // The bubble is a thin coloured frame; the picture inside has its own round corners,
            // a little tighter, so the frame is the same width all the way round.
            android.widget.FrameLayout(this).apply {
                contentDescription = message.fileName
                setBackgroundResource(if (mine) R.drawable.bubble_mine else R.drawable.bubble_other)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                setOnClickListener { openPicture(message) }
                val picture = android.widget.ImageView(context).apply {
                    adjustViewBounds = true
                    maxWidth = dp(220)
                    maxHeight = dp(220)
                    minimumWidth = dp(64)
                    minimumHeight = dp(64)
                    roundCorners(this, 16)
                }
                addView(picture, android.widget.FrameLayout.LayoutParams(wrap, wrap))
                val url = chatUrl()
                if (url != null) {
                    lifecycleScope.launch {
                        ChatFiles.picture(url, message.fileId)?.let {
                            picture.setImageBitmap(it)
                            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
                        }
                    }
                }
            }
        } else if (message.fileId.isNotEmpty() && message.voice == 0 && message.fileType in setOf("video/mp4", "video/webm")) {
            // A video shows in the chat as its first picture with a play button on it; a tap plays
            // it over the whole screen. Short ones are fetched straight away, large ones when tapped.
            android.widget.FrameLayout(this).apply {
                setBackgroundResource(if (mine) R.drawable.bubble_mine else R.drawable.bubble_other)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                contentDescription = "Video: ${message.fileName}"
                val still = android.widget.ImageView(context).apply {
                    roundCorners(this, 16)
                    adjustViewBounds = true
                    maxWidth = dp(220)
                    maxHeight = dp(260)
                    minimumWidth = dp(140)
                    minimumHeight = dp(100)
                }
                val play = TextView(context).apply {
                    text = "▶"
                    textSize = 22f
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(Color.argb(0xAA, 0, 0, 0))
                    }
                }
                addView(still, android.widget.FrameLayout.LayoutParams(wrap, wrap))
                addView(play, android.widget.FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
                var fetched: java.io.File? = null
                fun withVideo(quiet: Boolean, then: suspend (java.io.File) -> Unit) {
                    val url = chatUrl() ?: return
                    lifecycleScope.launch {
                        val file = fetched ?: ChatFiles.cached(this@MainActivity, url, message.fileId)
                        if (file == null) { if (!quiet) showNote("Could not get that video."); return@launch }
                        if (fetched == null) ChatFiles.videoFrame(file)?.let {
                            val atEnd = chatScroll.getChildAt(0).bottom - chatScroll.height - chatScroll.scrollY < dp(80)
                            still.setImageBitmap(it)
                            if (atEnd) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
                        }
                        fetched = file
                        then(file)
                    }
                }
                if (message.fileSize <= VIDEO_SHOWN_MAX) withVideo(quiet = true) {}
                setOnClickListener {
                    play.text = "…"
                    withVideo(quiet = false) { play.text = "▶"; VideoPlayer.show(this@MainActivity, it) }
                }
            }
        } else TextView(this).apply {
            text = message.text
            if (message.voice > 0) {
                // A voice message: plays on a tap, stops on another.
                val label = "Voice message ${VoiceNotes.length(message.voice)}"
                text = if (VoiceNotes.playingId == message.id) "❚❚ $label" else "▶ $label"
                setOnClickListener {
                    if (VoiceNotes.playingId == message.id) return@setOnClickListener VoiceNotes.stopPlaying()
                    val url = chatUrl() ?: return@setOnClickListener
                    lifecycleScope.launch {
                        val file = ChatFiles.cached(this@MainActivity, url, message.fileId)
                        if (file == null) return@launch showNote("Could not get that voice message.")
                        text = "❚❚ $label"
                        VoiceNotes.play(message.id, file) { text = "▶ $label" }
                    }
                }
            } else if (message.fileId.isNotEmpty()) {
                // Any other file: its name, to tap.
                text = "📎 ${message.fileName}"
                paint.isUnderlineText = true
                setOnClickListener { saveChatFile(message) }
            } else if (!message.info && android.util.Patterns.WEB_URL.matcher(message.text).find()) {
                // Web addresses can be tapped.
                android.text.util.Linkify.addLinks(this, android.text.util.Linkify.WEB_URLS)
                setLinkTextColor(Color.WHITE)
            }
            if (message.info) {
                textSize = 13f
                setTextColor(faint)
            } else {
                textSize = 16f
                setTextColor(Color.WHITE)
                setBackgroundResource(if (mine) R.drawable.bubble_mine else R.drawable.bubble_other)
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }
        }
        // A reply shows what it answers, small, above its own bubble.
        if (message.replyName.isNotEmpty() && !message.deleted) holder.addView(TextView(this).apply {
            text = "↩ ${message.replyName}: ${message.replyText}"
            // A tap on it goes to the message it answers.
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { jumpToMessage(message.replyId) }
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(faint)
        }, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply {
            gravity = side
            topMargin = dp(6)
            marginStart = dp(if (mine) 56 else 14)
            marginEnd = dp(if (mine) 14 else 56)
        })
        val likeSide = if (like) likePx(message.size) else wrap
        holder.addView(bubble, android.widget.LinearLayout.LayoutParams(likeSide, likeSide).apply {
            topMargin = dp(if (message.info) 8 else 3)
            gravity = side
            if (mine) marginStart = dp(56) else if (!message.info) marginEnd = dp(56)
        })
        if (message.info) return holder

        // The reactions: each kind once, then how many in all if more than one.
        if (message.reactions.isNotEmpty()) {
            val pill = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.reaction_pill)
                setPadding(dp(7), dp(3), dp(7), dp(3))
                setOnClickListener { messageMenu(message, bubble) }
            }
            message.reactions.values.distinct().forEach { kind ->
                val drawn = LikeIcons.drawn(kind)
                if (drawn != null) pill.addView(
                    android.widget.ImageView(this).apply { setImageResource(drawn) },
                    android.widget.LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(2) },
                ) else pill.addView(TextView(this).apply {
                    text = kind
                    textSize = 13f
                    setTextColor(Color.WHITE)
                }, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply { marginEnd = dp(2) })
            }
            if (message.reactions.size > 1) pill.addView(TextView(this).apply {
                text = message.reactions.size.toString()
                textSize = 12f
                setTextColor(Color.WHITE)
            })
            holder.addView(pill, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply {
                gravity = side
                topMargin = -dp(6)
                marginStart = dp(10)
                marginEnd = dp(10)
            })
        }
        // The first web address in a message is shown with its page's title, asked of the server.
        val link = if (message.fileId.isEmpty() && !message.info && !message.deleted) Regex("https?://\\S+").find(message.text)?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')') else null
        if (link != null) lifecycleScope.launch {
            val (title, site) = chat.preview(link) ?: return@launch
            if (holder.findViewWithTag<View>("preview") != null) return@launch
            holder.addView(TextView(this@MainActivity).apply {
                tag = "preview"
                text = android.text.SpannableStringBuilder(title).apply {
                    setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, length, 0)
                    val from = length
                    append("\n$site")
                    setSpan(android.text.style.RelativeSizeSpan(0.85f), from, length, 0)
                }
                textSize = 13f
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bubble_deleted)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link))) } }
            }, (holder.indexOfChild(bubble) + 1).coerceAtMost(holder.childCount), android.widget.LinearLayout.LayoutParams(wrap, wrap).apply {
                gravity = side
                topMargin = dp(2)
                marginStart = dp(if (mine) 56 else 10)
                marginEnd = dp(if (mine) 10 else 56)
            })
        }
        if (message.edited && !message.deleted) holder.addView(TextView(this).apply {
            text = "edited"
            textSize = 10f
            setTextColor(faint)
        }, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply {
            gravity = side
            marginStart = dp(14)
            marginEnd = dp(14)
        })
        if (message.deleted) return holder

        bubble.setOnLongClickListener { messageMenu(message, bubble); true }
        // A tap shows when it was sent, under it, and another tap hides that again. (A file or
        // picture opens on a tap instead.)
        if (!bubble.hasOnClickListeners() && message.time > 0) bubble.setOnClickListener {
            val shown = holder.findViewWithTag<View>("when")
            if (shown != null) return@setOnClickListener holder.removeView(shown)
            holder.addView(chatStamp(message.time).apply { tag = "when" }, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(4)
            })
        }
        return holder
    }

    /**
     * A time as the chat shows it, in the middle: "9:23 AM" today, "YESTERDAY AT 9:23 AM", the
     * weekday for the rest of the last week ("THU AT 9:23 AM"), and the date before that
     * ("DEC 15 AT 9:23 AM", with the year if it is not this one). The same as the web page's.
     */
    private fun chatStamp(time: Long) = TextView(this).apply {
        val sent = java.util.Date(time)
        val clock = android.text.format.DateFormat.getTimeFormat(this@MainActivity).format(sent)
        // Whole calendar days between then and now, whatever the time of day.
        val zone = java.time.ZoneId.systemDefault()
        val day = java.time.Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
        val today = java.time.LocalDate.now(zone)
        val daysAgo = java.time.temporal.ChronoUnit.DAYS.between(day, today)
        val words = when {
            daysAgo <= 0 -> clock
            daysAgo == 1L -> "Yesterday at $clock"
            daysAgo < 7 -> "${android.text.format.DateFormat.format("EEE", sent)} at $clock"
            day.year == today.year -> "${android.text.format.DateFormat.format("MMM d", sent)} at $clock"
            else -> "${android.text.format.DateFormat.format("MMM d, yyyy", sent)} at $clock"
        }
        text = words.uppercase()
        textSize = 11f
        letterSpacing = 0.04f
        setTextColor(Color.argb(0x99, 0xFF, 0xFF, 0xFF))
    }

    /** Every message shown, by its number: for the picture viewer and for search results. */
    private val shownMessages = java.util.TreeMap<Long, ChatClient.Message>()

    /** Opens the picture of [message] large, with the room's other pictures a swipe either way. */
    private fun openPicture(message: ChatClient.Message) {
        val url = chatUrl() ?: return
        val pictures = shownMessages.values.filter { it.fileId.isNotEmpty() && !it.deleted && ChatFiles.isPicture(it.fileType) }
        PictureViewer.show(this, lifecycleScope, url, pictures, pictures.indexOfFirst { it.id == message.id }) { saveChatFile(it) }
    }

    /** Forwarding: asks which of the other rooms this phone has been in, and sends the message (or its file) there. */
    private fun askForward(message: ChatClient.Message) {
        val server = serverInput.text.toString().trim()
        val here = chatUrl() ?: return
        val others = savedRooms().filter { it.name != roomInput.text.toString().trim() }.take(8)
        appDialog("Forward to", null, emptyList(), others.map { saved ->
            saved.name to { box: AppDialog ->
                box.dialog.dismiss()
                showNote("Forwarding to ${saved.name}…")
                val to = "${CallAddress.site(server)}/chat/${saved.name}"
                val me = myName.ifBlank { "Someone" }
                lifecycleScope.launch {
                    val sent = if (message.fileId.isNotEmpty()) {
                        ChatFiles.forward(this@MainActivity, here, message.fileId, message.fileName, message.fileType, to, saved.password, me)
                    } else chat.sendTo(to, saved.password, me, message.text, message.size)
                    showNote(if (sent) "Forwarded to ${saved.name}." else "It could not be forwarded there.")
                }
            }
        }, stacked = true)
    }

    /** Searching the room's messages: the server looks through all it keeps; a tap on a result goes to that message. */
    private fun askSearch() {
        val words = dialogField("Words to find", android.text.InputType.TYPE_CLASS_TEXT, 80)
        appDialog("Search messages", null, listOf(words), listOf("Search" to { box ->
            val typed = words.text.toString().trim()
            if (typed.isNotEmpty()) lifecycleScope.launch {
                val found = chat.search(typed)
                when {
                    found == null -> box.say("The server could not be reached.")
                    found.isEmpty() -> box.say("Nothing found.")
                    else -> {
                        box.dialog.dismiss()
                        appDialog(if (found.size == 1) "1 message" else "${found.size} messages", null, emptyList(), found.take(8).map { hit ->
                            "${hit.name}: ${hit.text}".take(40) to { results: AppDialog -> results.dialog.dismiss(); jumpToMessage(hit.id) }
                        }, stacked = true)
                    }
                }
            }
        }))
    }

    /** Whether this phone wrote [message]: by the phone's mark, or by name for a message from before there were marks. */
    private fun isMine(message: ChatClient.Message): Boolean =
        !message.info && if (message.by.isNotEmpty()) message.by == Device.by(this) else message.name == myName

    /** One's own message whose words are being changed: they are in the message box until sent. */
    private var editing: ChatClient.Message? = null

    private fun setEditing(message: ChatClient.Message) {
        setReply(null)
        editing = message
        findViewById<TextView>(R.id.chatReply).apply {
            visibility = View.VISIBLE
            text = "✕   Changing your message"
            setOnClickListener { chatInput.setText(""); setReply(null) }
        }
        chatInput.setText(message.text)
        chatInput.setSelection(chatInput.text.length)
        chatInput.requestFocus()
    }

    // Who is writing, and how far the others have read (see roomState in server/serve-viewer.js).
    private var typingSent = 0L
    private val hideTyping = Runnable { findViewById<View>(R.id.chatTyping).visibility = View.GONE }

    /** Tells the server this person is writing, at most every few seconds. */
    private fun tellTyping() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (chatInput.text.isBlank() || myName.isBlank() || now - typingSent < 3000) return
        typingSent = now
        lifecycleScope.launch { chat.typing(myName) }
    }


    /** A ringing call, while this app is on screen: the phone's ringtone and a card to answer on. */
    private var ringing: (() -> Unit)? = null

    private fun incomingRing(message: ChatClient.Message) {
        if (ringing != null || !CallApplication.onScreen || phase == Phase.STARTING_CALL || phase == Phase.IN_CALL) return
        val tone = runCatching {
            android.media.RingtoneManager.getRingtone(this, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE))
                ?.also { it.play() }
        }.getOrNull()
        var box: AppDialog? = null
        val giveUp = Runnable { ringing?.invoke(); showNote("Missed call from ${message.name}.") }
        val stop = {
            ringing = null
            runCatching { tone?.stop() }
            chatButton.removeCallbacks(giveUp)
            box?.dialog?.dismiss()
            Unit
        }
        ringing = stop
        box = appDialog(
            message.text, roomTitleOf(roomInput.text.toString().trim()), emptyList(),
            listOf(
                "Answer with voice" to { _: AppDialog -> stop(); joinCall(voice = true, video = false) },
                "Answer with video" to { _: AppDialog -> stop(); joinCall(voice = true, video = true) },
                "Decline" to { _: AppDialog -> stop() },
            ),
            stacked = true,
        )
        box.dialog.setOnDismissListener { if (ringing === stop) stop() }
        chatButton.postDelayed(giveUp, RoomWatchService.RING_MS)
    }

    /** Opened from the ringing notification: joins the call with voice. */
    private fun answerFrom(intent: Intent?) {
        if (intent?.action != RoomWatchService.ACTION_ANSWER) return
        intent.action = null
        getSystemService(android.app.NotificationManager::class.java).cancel(RoomWatchService.CALL_ID)
        chatButton.postDelayed({ if (phase != Phase.STARTING_CALL && phase != Phase.IN_CALL) joinCall(voice = true, video = false) }, 600)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        answerFrom(intent)
        if (intent.getBooleanExtra("peopleCheck", false)) checkPeopleFinder()
    }

    /**
     * A check for whoever builds the app, with no camera needed: starts the person detector, has
     * it look at an empty picture, and writes what came of it to the log.
     *     adb shell am start -n app.x6call/.MainActivity --ez peopleCheck true
     */
    private fun checkPeopleFinder() {
        lifecycleScope.launch(Dispatchers.Default) {
            val result = runCatching {
                val finder = PeopleFinder(this@MainActivity)
                val empty = android.graphics.Bitmap.createBitmap(480, 270, android.graphics.Bitmap.Config.ARGB_8888)
                val started = android.os.SystemClock.elapsedRealtime()
                val found = finder.find(empty, 0.0, 0.0, 1.0).size
                "working=${finder.working} people=$found in ${android.os.SystemClock.elapsedRealtime() - started} ms".also { finder.close() }
            }
            android.util.Log.i("PeopleFinder", "check: " + (result.getOrNull() ?: "failed: ${result.exceptionOrNull()}"))
        }
    }

    /** Where the call's sound comes out: a card listing what the phone has now. */
    private fun pickSound() {
        val outputs = SoundRoute.outputs(this)
        appDialog(
            "Sound output", null, emptyList(),
            outputs.map { output ->
                (output.label + if (output.current) "   ✓" else "") to { box: AppDialog ->
                    box.dialog.dismiss()
                    if (!SoundRoute.use(this, output.id)) showNote("Could not switch to ${output.label}.")
                }
            },
            stacked = true,
        )
    }

    // Sharing this phone's screen into the call, from the room's menu while in a call. The screen
    // goes out by ScreenShareService to a free place of the call, beside this phone's own picture
    // (that place is then not watched here, or the phone would show its own screen). Someone in
    // the call may ask to control the phone; its owner allows that one person, here.

    /** The place (1..PLACES) this phone's screen is going out to; 0 while it is not shared. */
    private var screenPlace = 0
    private var controlAskShownFor: String? = null

    private val askForScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val place = screenPlace
        val grant = result.data
        if (place == 0) return@registerForActivityResult
        if (result.resultCode != RESULT_OK || grant == null || phase != Phase.IN_CALL) {
            screenPlace = 0
            arrangeFeeds()
            return@registerForActivityResult
        }
        val server = serverInput.text.toString().trim()
        val room = roomInput.text.toString().trim()
        ScreenShareService.onStopped = { runOnUiThread { screenPlace = 0; controlAskShownFor = null; if (!isDestroyed) arrangeFeeds() } }
        ScreenShareService.start(
            this, result.resultCode, grant,
            "${CallAddress.media(server)}/$room$PLACE_SUFFIX$place/whip", "${CallAddress.site(server)}/chat/$room", myName, place,
        )
        showNote("Sharing your screen. Stop it from the room's menu or the notification.")
    }

    /** "Share your screen" / "Stop sharing your screen", in the room's menu during a call. */
    private fun shareScreen() {
        if (screenPlace != 0 || ScreenShareService.running) { ScreenShareService.stop(this); return }
        val free = remotePresent.indexOfFirst { !it }
        if (free < 0) return showNote("The call is full: $PLACES people are already talking or sharing.")
        screenPlace = free + 1
        askForScreen.launch(getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    /** On the phone that shares its screen: someone asks to control it. */
    private fun onScreenState(screen: ChatClient.Screen?) {
        val asking = screen?.asking
        if (screen == null || asking == null || screen.by != Device.by(this)) { if (asking == null) controlAskShownFor = null; return }
        if (controlAskShownFor == asking) return
        controlAskShownFor = asking
        val room = roomInput.text.toString().trim()
        fun answer(box: AppDialog, yes: Boolean) {
            box.dialog.dismiss()
            lifecycleScope.launch {
                askRooms(room, "control=allow", CallKey.value, org.json.JSONObject().put("key", Device.key(this@MainActivity)).put("yes", yes).toString())
                if (yes) showNote("$asking can now tap and swipe on this phone, until you stop sharing.")
            }
        }
        appDialog(
            "$asking asks to control this phone", "They could tap and swipe on your screen until you stop sharing it.", emptyList(),
            listOf(
                "Decline" to { box: AppDialog -> answer(box, false) },
                "Allow" to { box: AppDialog ->
                    if (RemoteControlService.running != null) answer(box, true)
                    else {
                        box.dialog.dismiss()
                        appDialog(
                            "Switch remote control on first",
                            "In the phone's Accessibility settings, turn on \"360 Call remote control\". Then come back and allow.", emptyList(),
                            listOf(
                                "Decline" to { second: AppDialog -> answer(second, false) },
                                "Open settings" to { _: AppDialog -> runCatching { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }; Unit },
                                "Allow now" to { second: AppDialog ->
                                    if (RemoteControlService.running != null) answer(second, true) else second.say("Remote control is still switched off.")
                                },
                            ),
                        )
                        Unit
                    }
                },
            ),
        )
    }

    private fun onChatState(state: ChatClient.State) {
        onScreenState(state.screen)
        val line = findViewById<TextView>(R.id.chatTyping)
        val others = if (state.typingByDevice) state.typing else state.typing.filter { it != myName }
        line.removeCallbacks(hideTyping)
        line.visibility = if (others.isEmpty()) View.GONE else View.VISIBLE
        if (others.isNotEmpty()) {
            line.text = if (others.size == 1) "${others[0]} is typing…" else "${others.dropLast(1).joinToString(", ")} and ${others.last()} are typing…"
            line.postDelayed(hideTyping, 6000)
        }
        // "Seen by …" stands under the last message each of the others has had on screen.
        val holders = (0 until chatMessages.childCount).mapNotNull { chatMessages.getChildAt(it) as? android.widget.LinearLayout }
        holders.forEach { holder -> holder.findViewWithTag<View>("seen")?.let { holder.removeView(it) } }
        // (Under the last real message at or before the place read to: words, a picture, a video
        // or a file, never a small notice such as "joined the room", which has no room for it.)
        val real = holders.filter { val id = it.tag as? Long; id != null && id !in infoIds }
        state.seen.entries.filter { state.typingByDevice || it.key != myName }
            .groupBy({ read -> real.lastOrNull { (it.tag as Long) <= read.value } }, { it.key }).forEach { (holder, names) ->
            if (holder == null) return@forEach
            holder.addView(TextView(this).apply {
                tag = "seen"
                text = "Seen by ${names.joinToString(", ")}"
                textSize = 10f
                setTextColor(Color.argb(0x99, 0xFF, 0xFF, 0xFF))
            }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
                marginEnd = (14 * resources.displayMetrics.density).toInt()
            })
        }
        markRead()
    }

    /** The newest message shown, and the newest the server has been told this person has seen. */
    private var lastShownId = 0L
    private var readSent = 0L

    /** Cuts [view]'s corners round, to a radius of [radiusDp]. */
    private fun roundCorners(view: View, radiusDp: Int) {
        val radius = radiusDp * resources.displayMetrics.density
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) { outline.setRoundRect(0, 0, v.width, v.height, radius) }
        }
        view.clipToOutline = true
    }

    /** The ids of the small notices in the chat ("joined the room"); a "Seen by" line never goes under one. */
    private val infoIds = HashSet<Long>()

    /**
     * Once the chat is really on screen: tells the server how far this person has read, and
     * remembers it on the phone for the "New messages" line the next time the room is opened.
     */
    private fun markRead() {
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) || !chatPanel.isShown) return
        val last = lastShownId
        if (last <= readSent) return
        readSent = last
        prefs.edit().putLong("read_" + roomInput.text.toString().trim(), last).apply()
        if (myName.isNotBlank()) lifecycleScope.launch { chat.seen(last, myName) }
    }

    /** The message being answered, while a reply is being written. */
    private var replyingTo: ChatClient.Message? = null

    /** Starts a reply to [message] (shown in a bar above the message box), or with null stops replying. */
    private fun setReply(message: ChatClient.Message?) {
        editing = null
        replyingTo = message
        val bar = findViewById<TextView>(R.id.chatReply)
        bar.visibility = if (message == null) View.GONE else View.VISIBLE
        if (message == null) return
        val what = if (message.fileId.isNotEmpty()) "📎 ${message.fileName}" else message.text
        bar.text = "✕   Replying to ${if (isMine(message)) "yourself" else message.name}: $what"
        bar.setOnClickListener { setReply(null) }
        chatInput.requestFocus()
    }

    /** A message's menu: the reactions to give it, then Reply, Copy, and Delete on one's own. */
    private fun messageMenu(message: ChatClient.Message, anchor: View) {
        val me = myName.ifBlank { "Someone" }
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        val fill = FrameLayout.LayoutParams.MATCH_PARENT
        // The whole screen dims; the reactions float in a pill by the message, and what can be
        // done with it runs along the bottom. A tap anywhere else closes it.
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(0x73, 0, 0, 0))
            setOnClickListener { dialog.dismiss() }
        }

        val pill = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.settings_panel)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            isClickable = true
        }
        val mineNow = message.reactions[me]
        REACTIONS.forEachIndexed { i, kind ->
            val drawn = LikeIcons.drawn(kind)
            val button: View = if (drawn != null) ImageButton(this).apply {
                setImageResource(drawn)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(dp(7), dp(7), dp(7), dp(7))
            } else TextView(this).apply {
                text = kind
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }
            button.contentDescription = REACTION_NAMES[i]
            button.setBackgroundResource(R.drawable.round_button)
            // The one already given stands out; the rest have no background of their own.
            button.backgroundTintList = ColorStateList.valueOf(if (kind == mineNow) Color.argb(0x55, 0xFF, 0xFF, 0xFF) else Color.TRANSPARENT)
            button.setOnClickListener {
                dialog.dismiss()
                lifecycleScope.launch { if (!chat.react(message.id, me, kind)) showNote("The reaction could not be sent.") }
            }
            pill.addView(button, android.widget.LinearLayout.LayoutParams(dp(44), dp(44)).apply { if (i > 0) marginStart = dp(2) })
        }
        val pillPlace = FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        root.addView(pill, pillPlace)
        pill.visibility = View.INVISIBLE
        root.post {
            // Just above the message, or just below it when there is no room above.
            val at = IntArray(2).also { anchor.getLocationOnScreen(it) }
            val origin = IntArray(2).also { root.getLocationOnScreen(it) }
            val above = at[1] - origin[1] - pill.height - dp(8)
            val top = if (above >= dp(32)) above else at[1] - origin[1] + anchor.height + dp(8)
            pillPlace.topMargin = top.coerceIn(dp(32), (root.height - pill.height - dp(120)).coerceAtLeast(dp(32)))
            pill.layoutParams = pillPlace
            pill.visibility = View.VISIBLE
        }

        val bar = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(0x20, 0x2A, 0x63))
            setPadding(dp(8), dp(12), dp(8), dp(28))
            isClickable = true
        }
        fun action(label: String, icon: Int, run: () -> Unit) {
            bar.addView(TextView(this).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
                compoundDrawablePadding = dp(4)
                setPadding(0, dp(6), 0, dp(6))
                setOnClickListener { dialog.dismiss(); run() }
            }, android.widget.LinearLayout.LayoutParams(0, wrap, 1f))
        }
        action("Reply", R.drawable.ic_reply) { setReply(message) }
        if (message.fileId.isEmpty() && message.text.isNotEmpty()) action("Copy", R.drawable.ic_copy) {
            (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("message", message.text))
        }
        if (message.fileId.isNotEmpty()) action("Save", R.drawable.ic_save) { saveChatFile(message) }
        if (savedRooms().any { it.name != roomInput.text.toString().trim() }) action("Forward", R.drawable.ic_forward) { askForward(message) }
        if (isMine(message) && message.fileId.isEmpty() && message.text.isNotEmpty() && message.text !in LIKES) {
            action("Edit", R.drawable.ic_edit) { setEditing(message) }
        }
        if (isMine(message)) action("Delete", R.drawable.ic_delete) {
            lifecycleScope.launch { if (!chat.delete(message.id, me)) showNote("The message could not be deleted.") }
        }
        root.addView(bar, FrameLayout.LayoutParams(fill, wrap, Gravity.BOTTOM))

        dialog.setContentView(root)
        dialog.window?.setLayout(fill, fill)
        dialog.show()
    }

    private fun styleChatButton() {
        chatButton.backgroundTintList = ColorStateList.valueOf(if (chatUnread > 0) COLOR_UNREAD else COLOR_CONTROL)
        chatButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
        // The number of unread messages sits in the button's corner.
        val badge = chatButton.foreground as? CountBadge
            ?: CountBadge(resources.displayMetrics.density).also { chatButton.foreground = it }
        badge.count = chatUnread
    }

    /** A few seconds of text at the top of the screen, also during a call. */
    private fun showNote(text: String) {
        statusText.removeCallbacks(hideStatus)
        statusText.text = text
        statusText.visibility = View.VISIBLE
        statusText.postDelayed(hideStatus, STATUS_VISIBLE_MS)
    }

    // endregion

    override fun onDestroy() {
        if (usbReceiverRegistered) {
            runCatching { unregisterReceiver(usbPermissionReceiver) }
            usbReceiverRegistered = false
        }
        floatingCall.release()
        releaseEverything()
        super.onDestroy()
    }

    // endregion
    // region camera connection

    private fun findCameraUsbDevice(): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { it.vendorId == 0x2e1a || it.vendorId == 0x4255 }

    private fun connectCamera() {
        val usbDevice = findCameraUsbDevice()
        if (usbDevice == null) {
            resumeCallWhenReady = false
            render("No camera found on USB. Plug in the X6 and set its USB mode to Android.")
            return
        }
        if (!usbManager.hasPermission(usbDevice)) {
            requestUsbPermission(usbDevice)
            return
        }

        // The picture size is fixed for as long as the camera stays connected.
        sendResolution = resolutions[resolutionSpinner.selectedItemPosition]
        prefs.edit().putInt("resolution", resolutionSpinner.selectedItemPosition).apply()

        setPhase(Phase.CONNECTING, "Connecting to camera…")
        log("Camera on USB: vendor ${"%04x".format(usbDevice.vendorId)} product ${"%04x".format(usbDevice.productId)}")
        lifecycleScope.launch {
            // The first attempt right after plugging in or granting USB access can be refused while
            // the camera is still settling, so try a few times before giving up.
            var lastError: Throwable? = null
            for (attempt in 1..CONNECT_ATTEMPTS) {
                val device = CameraDevice.get(ConnectType.USB)
                val result = device.connect()
                if (result.isSuccess) {
                    log("USB connected (attempt $attempt)")
                    camera = device
                    device.registerDisconnectListener(disconnectListener)
                    startPreview(device)
                    return@launch
                }
                lastError = result.exceptionOrNull()
                log("USB connect attempt $attempt failed: ${lastError?.message}")
                if (attempt < CONNECT_ATTEMPTS) delay(CONNECT_RETRY_DELAY_MS)
            }
            resumeCallWhenReady = false
            setPhase(
                Phase.DISCONNECTED,
                "Could not connect: ${lastError?.message ?: "unknown error"}. " +
                    "Close any other app that uses the camera, then try again.",
            )
        }
    }

    private fun requestUsbPermission(usbDevice: UsbDevice) {
        if (!usbReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                usbPermissionReceiver,
                IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            usbReceiverRegistered = true
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val pending = PendingIntent.getBroadcast(
            this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        render("Allow USB access to the camera in the prompt…")
        usbManager.requestPermission(usbDevice, pending)
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            // Ask the system rather than trusting the broadcast's extras.
            val device = findCameraUsbDevice()
            if (device != null && usbManager.hasPermission(device)) {
                if (phase == Phase.DISCONNECTED) connectCamera()
            } else {
                resumeCallWhenReady = false
                render("USB access to the camera was not allowed.")
            }
        }
    }

    private val disconnectListener = object : DisconnectListener {
        override fun onDisconnect(throwable: Throwable?) {
            runOnUiThread {
                log("Camera disconnected: ${throwable?.message ?: "no reason given"}")
                disconnectCamera("Camera disconnected")
            }
        }
    }

    private fun disconnectCamera(message: String) {
        directCam?.stop()
        directCam = null
        babyCamWanted = false
        releaseEverything()
        setPhase(Phase.DISCONNECTED, message)
    }

    // endregion
    // region preview

    private suspend fun startPreview(device: CameraDevice) {
        setPhase(Phase.STARTING_PREVIEW, "Starting preview…")

        if (!ensureBothLenses(device)) {
            disconnectCamera("The camera would not switch to 360 (dual-lens) mode. Choose it on the camera, then connect again.")
            return
        }

        // The SDK draws the stitched picture onto this surface as well as onto the screen.
        val sender = WhipPublisher(this, ::logFromAnyThread)
        publisher = sender
        sender.onStateChange = { state -> runOnUiThread { onCallStateChange(state) } }
        val surface = sender.createInputSurface(sendResolution.width, sendResolution.height)
        selfFeed.start(sender.eglContext)
        remoteFeeds.forEach { it.start(sender.eglContext) }
        sender.showLocalVideoOn(selfFeed)
        arrangeFeeds()
        // Troubleshooting aid: `am start ... --es preview plain|stitch` narrows down which part of
        // the setup a problem follows. Normal launches carry no such extra.
        val variant = intent.getStringExtra("preview")
        if (variant != null) log("Preview test variant: $variant")
        previewParams = when (variant) {
            "plain" -> PreviewParams(isGestureEnabled = true)
            "stitch" -> PreviewParams(isGestureEnabled = false, renderModel = RenderModel.PLANE_STITCH)
            else -> PreviewParams(
                isGestureEnabled = false,
                // PLANE_STITCH is the flat 2:1 picture a 360 viewer expects.
                renderModel = RenderModel.PLANE_STITCH,
                cameraRenderSurface = surface,
                cameraRenderSurfaceWidth = sendResolution.width,
                cameraRenderSurfaceHeight = sendResolution.height,
            )
        }

        val view = InstaCapturePlayerView(this).also {
            it.setListener(playerViewListener)
            it.setLifecycle(lifecycle)
        }
        previewView = view
        previewContainer.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        previewPlaceholder.visibility = View.GONE

        runCatching {
            device.preview.init(application)
            device.preview.registerCameraStreamListener(streamListener)
            device.preview.startStream()
        }.onFailure {
            log("startStream failed: ${it.message}")
            disconnectCamera("Preview failed: ${it.message ?: "unknown error"}")
        }
    }

    /**
     * Makes sure both lenses are active; a single lens cannot give a 360 picture.
     * The camera confirms a lens change a moment after it is asked, so this waits for it.
     */
    private suspend fun ensureBothLenses(device: CameraDevice): Boolean {
        val lens = device.capture.lensType
        var current = lens.getValue().getOrNull()
        log("Lens mode: ${current ?: "unknown"}")
        if (current == SensorMode.ALL) return true

        lens.setValue(SensorMode.ALL)
            .onFailure { log("Could not switch to dual-lens mode: ${it.message}") }
        for (check in 1..LENS_SWITCH_CHECKS) {
            delay(LENS_SWITCH_CHECK_DELAY_MS)
            current = lens.getValue().getOrNull()
            if (current == SensorMode.ALL) break
        }
        log("Lens mode after switching: ${current ?: "unknown"}")
        return current == SensorMode.ALL
    }

    private val streamListener = object : CameraStreamListener {
        override fun onOpening() {}

        override fun onOpened() {
            // Called off the main thread once the camera's stream is flowing.
            runCatching { camera?.preview?.requestStreamIframe() }
            runOnUiThread {
                val view = previewView ?: return@runOnUiThread
                val params = previewParams ?: return@runOnUiThread
                log("Preview stream opened")
                view.destroyRender()
                view.prepare(params)
                view.play()
            }
        }

        override fun onIdle() {}

        override fun onParamsChanged(paramsUpdate: PreviewStreamParamsUpdate) {
            val view = previewView ?: return
            if (paramsUpdate.previewWidth > 0 && paramsUpdate.previewHeight > 0 && paramsUpdate.previewFps > 0) {
                view.setPreviewResolution(paramsUpdate.previewWidth, paramsUpdate.previewHeight)
                view.setFps(paramsUpdate.previewFps)
                logFromAnyThread(
                    "Camera stream ${paramsUpdate.previewWidth}x${paramsUpdate.previewHeight} @ ${paramsUpdate.previewFps}fps",
                )
            }
            paramsUpdate.windowCropInfo?.let { crop ->
                view.setWindowCropInfo(
                    WindowCropInfo(
                        srcWidth = crop.src_width,
                        srcHeight = crop.src_height,
                        dstWidth = crop.dst_width,
                        dstHeight = crop.dst_height,
                        offsetX = crop.crop_offset_x,
                        offsetY = crop.crop_offset_y,
                    ),
                )
            }
        }
    }

    private val playerViewListener = object : PlayerViewListener {
        override fun onLoadingStatusChanged(isLoading: Boolean) {}

        override fun onLoadingFinish() {
            val device = camera
            val pipeline = previewView?.getPipeline()
            if (device == null || pipeline == null) {
                runOnUiThread { disconnectCamera("Preview failed: camera went away") }
                return
            }
            // The player reads the camera's frames through this pipeline.
            device.preview.setPipeline(pipeline)
            runCatching { device.preview.requestStreamIframe() }
            runOnUiThread {
                if (phase == Phase.STARTING_PREVIEW) {
                    setPhase(Phase.READY, "Camera ready")
                    watchFrameRate()
                }
            }
        }

        override fun onFail(exception: InstaException) {
            runOnUiThread {
                log("Preview player failed: ${exception.message}")
                disconnectCamera("Preview failed: ${exception.message ?: "unknown error"}")
            }
        }

        override fun onFirstFrameRendered() {}

        override fun onReleaseCameraPipeline() {
            camera?.preview?.setPipeline(null)
        }
    }

    /**
     * Measures how many stitched frames per second reach the sender. Nothing can be sent until
     * they do, so the first figure is logged and a missing feed is called out.
     */
    private fun watchFrameRate() {
        frameRateJob?.cancel()
        frameRateJob = lifecycleScope.launch {
            var last = publisher?.framesReceived ?: 0
            var reported = false
            var quietChecks = 0
            var stalledChecks = 0
            var healthyChecks = 0
            while (isActive) {
                delay(FRAME_RATE_INTERVAL_MS)
                val now = publisher?.framesReceived ?: return@launch
                val fps = (now - last) * 1000 / FRAME_RATE_INTERVAL_MS
                last = now
                // To the system log only: a running record for troubleshooting over adb.
                android.util.Log.d(TAG, "frames: $fps fps (total $now)")

                if (fps > 0 && !reported) {
                    reported = true
                    log("Stitched 360 video ready to send: $sendResolution, $fps fps")
                } else if (fps == 0L && !reported && ++quietChecks == 3) {
                    log("No stitched video from the camera yet; a call would show a blank picture")
                }

                if (fps > 0) {
                    stalledChecks = 0
                    if (++healthyChecks >= HEALTHY_CHECKS_TO_RESET) stallReconnects = 0
                    if (resumeCallWhenReady && phase == Phase.READY) {
                        resumeCallWhenReady = false
                        log("Video is back; resuming the call")
                        startCall()
                    }
                } else {
                    // Also covers a stream that stops before it ever got going.
                    healthyChecks = 0
                    if (++stalledChecks == STALLED_CHECKS_BEFORE_RECONNECT) {
                        reconnectAfterStall()
                        return@launch
                    }
                }
            }
        }
    }

    /**
     * The camera sometimes stops sending video without saying why. Asking for the stream again
     * does not bring it back, but a fresh camera connection does, so reconnect — only a few times
     * in a row, so a camera that is really gone does not loop forever.
     */
    private fun reconnectAfterStall() {
        val wasInCall = phase == Phase.STARTING_CALL || phase == Phase.IN_CALL || resumeCallWhenReady
        if (stallReconnects >= MAX_STALL_RECONNECTS) {
            resumeCallWhenReady = false
            disconnectCamera("The camera is not sending video. Check the camera, then connect again.")
            return
        }
        stallReconnects++
        resumeCallWhenReady = wasInCall
        disconnectCamera("Camera stopped sending video; reconnecting (try $stallReconnects of $MAX_STALL_RECONNECTS)…")
        // Not the frame-rate job: disconnecting has just cancelled that one.
        lifecycleScope.launch {
            delay(RECONNECT_PAUSE_MS)
            if (phase == Phase.DISCONNECTED) connectCamera()
        }
    }

    // endregion
    // region call

    private fun hasMicrophonePermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Asked once per launch; a call without the microphone still sends video and plays sound. */
    private val microphoneRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) log("Microphone not allowed; viewers will not hear this phone")
            if (phase == Phase.READY) startCall()
        }

    /**
     * Starts the call. With [reconnecting], the call was up and its connection dropped: it keeps
     * trying for a while (a weak signal, a hop between Wi-Fi and mobile data) before giving up.
     */
    // Baby cam: the 360 camera's picture and this phone's microphone, answered to viewers by this
    // phone itself (DirectCam), with no server and no internet. The other phone joins the same
    // Wi-Fi, or this phone's hotspot, and scans the code shown here.
    private var babyCamWanted = false
    private var directCam: DirectCam? = null

    private fun startBabyCam() {
        if (phase == Phase.STARTING_CALL || phase == Phase.IN_CALL) return showNote("End the call first.")
        if (DirectCallActivity.localAddress(this) == null) {
            return showNote("Join a Wi-Fi network, or turn on this phone's hotspot, then try again.")
        }
        babyCamWanted = true
        showRooms(false)
        // Connects the camera first if need be; startCall then takes the baby cam's turn.
        joinCall(voice = true, video = true)
    }

    private fun hostBabyCam(sender: WhipPublisher, room: String, withMicrophone: Boolean) {
        val address = DirectCallActivity.localAddress(this)
        val cam = DirectCam(sender, room, sendResolution.mbps * 1_000_000, withMicrophone, ::logFromAnyThread)
        if (address == null || !cam.start()) {
            babyCamWanted = false
            return render(if (address == null) "The Wi-Fi or hotspot is gone, so the baby cam was not started." else "The baby cam could not be started on this phone.")
        }
        directCam = cam
        applyCallToggles()
        setPhase(Phase.IN_CALL, "Baby cam is on")
        log("Baby cam answering at $address:${DirectCam.PORT}, room $room")
        val code = android.widget.ImageView(this).apply {
            setImageBitmap(DirectCallActivity.qrCode("${DirectCam.CODE_PREFIX}$address:$room"))
            adjustViewBounds = true
        }
        appDialog(
            "Baby cam is on",
            "On the other phone, on the same Wi-Fi or this phone's hotspot: Phone to Phone, Join, then scan this code. " +
                "The moon button darkens this screen; the camera and microphone keep going.",
            listOf(code),
            listOf("Done" to { box: AppDialog -> box.dialog.dismiss() }),
        )
    }

    private fun startCall(reconnecting: Boolean = false) {
        val sender = publisher ?: return
        val (server, room) = readServerAndRoom() ?: return

        if (!hasMicrophonePermission() && !microphoneAsked) {
            microphoneAsked = true
            microphoneRequest.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val withMicrophone = hasMicrophonePermission()
        if (babyCamWanted) {
            if (directCam == null) hostBabyCam(sender, room, withMicrophone)
            return
        }

        val whipUrl = "${CallAddress.media(server)}/$room/whip"
        viewerLinkText.text = "Link for friends: ${CallAddress.link(server, room)}"
        setPhase(Phase.STARTING_CALL, if (reconnecting) "Connection lost. Reconnecting…" else "Connecting call…")
        log("Sending to $whipUrl at up to ${sendResolution.mbps} Mbps")

        callJob?.cancel()
        callJob = lifecycleScope.launch {
            val giveUpAt = android.os.SystemClock.elapsedRealtime() + if (reconnecting) RECONNECT_FOR_MS else 0L
            while (true) {
                // Null means there is nothing more to do here: the call is up, or was ended meanwhile.
                val failure = connectCall(sender, server, room, whipUrl, withMicrophone) ?: return@launch
                if (phase != Phase.STARTING_CALL || publisher !== sender) return@launch
                if (android.os.SystemClock.elapsedRealtime() >= giveUpAt) {
                    endCall(failure)
                    return@launch
                }
                log("Not reconnected yet ($failure); trying again")
                dropCallLinks(sender)
                delay(RECONNECT_EVERY_MS)
                if (phase != Phase.STARTING_CALL || publisher !== sender) return@launch
            }
        }
    }

    /** Closes the links of a call without ending the call itself, so that it can be connected again. */
    private fun dropCallLinks(sender: WhipPublisher) {
        talkbackJob?.cancel()
        talkbackJob = null
        sender.stop()
        remotePresent.fill(false)
    }

    /** One try at connecting the call. Returns what went wrong, or null if nothing is left to do. */
    private suspend fun connectCall(
        sender: WhipPublisher,
        server: String,
        room: String,
        whipUrl: String,
        withMicrophone: Boolean,
    ): String? {
        run {
            if (!canReach(server, CallAddress.port(server))) {
                log("No answer from $server:${CallAddress.port(server)}")
                return if (CallAddress.isPublic(server)) {
                    "Call failed: this phone cannot reach $server. Check the phone's internet " +
                        "connection and that the server is running."
                } else {
                    "Call failed: this phone cannot reach the media server at $server. Check that the " +
                        "phone is on the same Wi-Fi as the server and that the server is running."
                }
            }
            if (phase != Phase.STARTING_CALL || publisher !== sender) return null

            useSpeakerphone(true)
            applyCallToggles()
            linkFailed = false
            sender.start(whipUrl, sendResolution.mbps * 1_000_000, withAudio = withMicrophone)
                .onFailure {
                    log("Could not start sending: ${it.message}")
                    return "Call failed: ${it.message ?: "unknown error"}"
                }
            if (phase != Phase.STARTING_CALL || publisher !== sender) return null
            log("Media server accepted the call" + if (withMicrophone) " (video and microphone)" else " (video only)")

            // Viewers who press Talk publish their voice to a second path named after the room.
            talkbackJob?.cancel()
            talkbackJob = lifecycleScope.launch {
                // The sharp picture of the part being looked at, and fitting the whole 360
                // picture to the connection; both for the length of this connection.
                sharpSending = false
                launch {
                    SharpView(sender, ::logFromAnyThread).also { sharpView = it }.run(
                        looksUrl = "${CallAddress.site(server)}/chat/$room",
                        whipUrl = "${CallAddress.media(server)}/$room$SHARP_SUFFIX/whip",
                    ) { sending -> sharpSending = sending }
                }
                launch { fitVideoToConnection(sender) }
                launch { followPlaceNames(server, room) }
                // Written in the chat so that others' phones can tell them (RoomWatchService).
                if (myName.isNotBlank()) launch { chat.send(myName, "$myName ${RoomWatchService.JOINED}", info = true) }
                launch { followHostLook(server, room) }
                // On a poor connection the others' video is dropped and their sound kept; said
                // on screen, where a tap asks for video again.
                launch {
                    val note = findViewById<TextView>(R.id.soundOnlyNote)
                    note.setOnClickListener { sender.tryVideoAgain() }
                    sender.watchQuality { soundOnly -> note.visibility = if (soundOnly) View.VISIBLE else View.GONE }
                }
                // Everyone else in the call sends from a numbered place; listen to all of them.
                remoteFeeds.forEachIndexed { index, feed ->
                    launch {
                        val place = "${CallAddress.media(server)}/$room$PLACE_SUFFIX${index + 1}/whep"
                        val onPresent = { here: Boolean ->
                            if (publisher === sender) {
                                remotePresent[index] = here
                                showWaiting()
                                arrangeFeeds()
                            }
                        }
                        sender.listen(place, feed, onPresent) { showing ->
                            runOnUiThread {
                                // Word from a call that has since been torn down no longer counts.
                                if (publisher !== sender) return@runOnUiThread
                                remoteHasVideo[index] = showing
                                log("Person ${index + 1} " + if (showing) "is sharing their camera" else "stopped their camera")
                                arrangeFeeds()
                            }
                        }
                    }
                }
            }

            // The server has agreed; the video link itself still has to come up.
            val deadline = android.os.SystemClock.elapsedRealtime() + CALL_START_TIMEOUT_MS
            while (phase == Phase.STARTING_CALL && !linkFailed && android.os.SystemClock.elapsedRealtime() < deadline) {
                delay(200)
            }
            return if (phase == Phase.STARTING_CALL) "Call failed: the video link to the media server did not come up." else null
        }
    }

    /**
     * Keeps the whole 360 picture at a size the connection can carry: it steps down as soon as the
     * connection cannot keep up, and back up once it has clearly recovered. The size chosen in the
     * settings is the largest it goes. While the sharp picture of the part being looked at is
     * going out as well, the whole picture only has to be good enough for turning, so it is sent
     * as a small preview (PREVIEW_360_WIDTH across).
     */
    private suspend fun fitVideoToConnection(sender: WhipPublisher) {
        val sizes = resolutions.filter { it.width <= sendResolution.width }.sortedBy { it.width }
        if (sizes.isEmpty()) return
        var step = sizes.lastIndex
        var applied = -1
        var appliedSharp = false
        var goodChecks = 0
        while (true) {
            val sharp = sharpSending
            if (!sharp) {
                val mbps = sender.availableBitrate()?.div(1_000_000)
                when {
                    mbps == null -> Unit
                    step > 0 && mbps < sizes[step].mbps * STEP_DOWN_BELOW -> {
                        step--
                        goodChecks = 0
                    }
                    step < sizes.lastIndex && mbps > sizes[step + 1].mbps * STEP_UP_ABOVE -> {
                        if (++goodChecks >= GOOD_CHECKS_TO_STEP_UP) {
                            step++
                            goodChecks = 0
                        }
                    }
                    else -> goodChecks = 0
                }
            }
            val use = if (sharp) 0 else step
            if (use != applied || sharp != appliedSharp) {
                applied = use
                appliedSharp = sharp
                // (Under the sharp picture the whole one is a preview for turning the view and for
                // spotting movement: smaller than any size in the settings, at a low data rate.)
                val width = if (sharp) PREVIEW_360_WIDTH else sizes[use].width
                val height = if (sharp) PREVIEW_360_WIDTH / 2 else sizes[use].height
                sender.limitVideoSize(width, height)
                sender.limitVideoBitrate(if (sharp) PREVIEW_360_BPS else sendResolution.mbps * 1_000_000)
                log(
                    "360 picture now sent at $width×$height" +
                        if (sharp) " (small: the sharp view carries the detail)" else " (fitted to the connection)",
                )
            }
            delay(FIT_CHECK_MS)
        }
    }

    private fun onCallStateChange(state: WhipPublisher.State) {
        when (state) {
            WhipPublisher.State.CONNECTED -> {
                linkDownJob?.cancel()
                if (phase == Phase.STARTING_CALL) setPhase(Phase.IN_CALL, inCallStatus(null))
            }
            // A short gap often heals by itself; one that lasts gets a fresh connection.
            WhipPublisher.State.DISCONNECTED ->
                if (phase == Phase.IN_CALL) {
                    log("Connection to the media server interrupted; waiting for it to recover")
                    linkDownJob?.cancel()
                    linkDownJob = lifecycleScope.launch {
                        delay(LINK_DOWN_GRACE_MS)
                        if (phase == Phase.IN_CALL) reconnectCall()
                    }
                }
            WhipPublisher.State.FAILED -> {
                linkFailed = true
                if (phase == Phase.IN_CALL) reconnectCall()
            }
        }
    }

    /** The call's connection dropped: keep the call and the camera, and connect again. */
    private fun reconnectCall() {
        val sender = publisher ?: return
        linkDownJob?.cancel()
        log("Connection to the media server lost; reconnecting")
        dropCallLinks(sender)
        startCall(reconnecting = true)
    }

    /** Pushes the mute and video switches to the sender and shows them on the buttons. */
    private fun applyCallToggles() {
        publisher?.microphoneMuted = microphoneMuted
        publisher?.soundOff = soundOff
        publisher?.videoPaused = videoPaused
        styleToggle(muteButton, microphoneMuted, R.drawable.ic_mic, R.drawable.ic_mic_off, R.string.mute, R.string.unmute)
        styleToggle(videoButton, videoPaused, R.drawable.ic_videocam, R.drawable.ic_videocam_off, R.string.video_off, R.string.video_on)
        if (outsideCall()) {
            // Outside a call the camera button is not a switch: green, it joins with voice and video.
            videoButton.setImageResource(R.drawable.ic_videocam)
            videoButton.backgroundTintList = ColorStateList.valueOf(COLOR_START_CALL)
            videoButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
            videoButton.contentDescription = getString(R.string.join_video)
        }
        // This phone's own picture dims while it is not being sent.
        selfFeed.alpha = if (videoPaused) 0.35f else 1f
        lowPower.showMic(microphoneMuted)
        updateFloatingCall()
    }

    /** A switched-off control turns solid white with a dark, struck-through icon. */
    private fun styleToggle(button: ImageButton, off: Boolean, icon: Int, offIcon: Int, label: Int, offLabel: Int) {
        button.setImageResource(if (off) offIcon else icon)
        button.backgroundTintList = ColorStateList.valueOf(if (off) Color.WHITE else COLOR_CONTROL)
        button.imageTintList = ColorStateList.valueOf(if (off) Color.BLACK else Color.WHITE)
        button.contentDescription = getString(if (off) offLabel else label)
    }

    // region feeds and fading controls

    /**
     * Lays the pictures out like a group video call: one fills the screen and the rest form a grid
     * of small tiles, across the top when the phone is upright and down the side away from the
     * controls when it is sideways. Tapping a tile makes that picture the full-screen one. Left
     * alone, the first person sharing a camera is full screen, or this phone's own picture if
     * nobody is.
     */
    private fun arrangeFeeds() {
        val root = findViewById<FrameLayout>(R.id.root)
        if (root.width == 0) {
            root.post { arrangeFeeds() }
            return
        }
        // (This phone's picture is for a call: with the camera ready and no call on, the 360
        // picture is not shown behind the room's chat.)
        val haveSelf = publisher != null && !outsideCall()
        val showing = buildList<View> {
            if (haveSelf) add(selfFeed)
            remoteFeeds.forEachIndexed { index, feed ->
                // Someone with sound only is shown as a person, so that they are not forgotten.
                // (The place this phone's own screen goes out to is left out.)
                if (index + 1 == screenPlace) return@forEachIndexed
                if (remoteHasVideo[index]) add(feed) else if (remotePresent[index]) add(remoteAvatars[index])
            }
        }
        // Only a real picture is ever the large one.
        val large: View? = chosenLarge?.takeIf { it in showing }
            ?: showing.firstOrNull { it !== selfFeed && it is FeedView }
            ?: showing.firstOrNull { it is FeedView }
        (remoteFeeds + remoteAvatars + selfFeed).forEach { if (it !in showing) it.visibility = View.GONE }

        large?.apply {
            visibility = View.VISIBLE
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            translationX = 0f
            translationY = 0f
            elevation = 0f
            tag = null
        }

        val density = resources.displayMetrics.density
        // With the room's chat over the whole screen (the back arrow in a call), the call is its
        // large picture alone, small and rounded, floating over the chat under the top row. It
        // can be dragged anywhere; a tap goes back to the call.
        if (chatOverCall && !floating && !outsideCall()) {
            for (feed in remoteFeeds + remoteAvatars + selfFeed) {
                if (feed !== large) feed.visibility = View.GONE
                feed.clipToOutline = feed === large
            }
            val listed = listOf(topBar, findViewById<View>(R.id.lockHint), aimMarker, controlBar, chatPanel, backButton, roomTitle, lockButton, shareButton, aimButton, spotsButton, lowPowerButton, roomsPanel, addRoomButton)
            listed.forEach { root.bringChildToFront(it) }
            large?.apply {
                val upright = root.height >= root.width
                val wide = this === selfFeed // the 360 view is a wide picture
                val width = ((if (wide) 176 else if (upright) 112 else 150) * density).toInt()
                val height = ((if (wide) 110 else if (upright) 150 else 112) * density).toInt()
                val edge = (12 * density).toInt()
                val left = root.width - root.paddingLeft - root.paddingRight - width - edge
                val top = (72 * density).toInt()
                floatMinX = -left.toFloat()
                floatMaxX = edge.toFloat()
                floatMinY = -top.toFloat()
                floatMaxY = (root.height - root.paddingTop - root.paddingBottom - height - top).toFloat()
                miniX = miniX.coerceIn(floatMinX, floatMaxX)
                miniY = miniY.coerceIn(floatMinY, floatMaxY)
                layoutParams = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT).apply {
                    leftMargin = left
                    topMargin = top
                }
                translationX = miniX
                translationY = miniY
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) =
                        outline.setRoundRect(0, 0, view.width, view.height, 16 * density)
                }
                elevation = 8 * density
                tag = MINI_FRAME
                root.bringChildToFront(this)
            }
            listOf(setupScrim, settingsButton, setupPanel).forEach { root.bringChildToFront(it) }
            previewPlaceholder.visibility = View.GONE
            return
        }

        // The grid. A tile is square, except the stitched 360 picture, which is a 2:1 strip.
        val rotation = screenRotation()
        val sideways = rotation == android.view.Surface.ROTATION_90 || rotation == android.view.Surface.ROTATION_270
        val tile = (96 * density).toInt()
        // Tiles touch each other and the edges of the screen.
        val roomAcross = root.width - root.paddingLeft - root.paddingRight
        val roomDown = root.height - root.paddingTop - root.paddingBottom
        var x = 0
        var y = 0
        // Just two pictures: the small one floats over the large one, rounded, and can be dragged
        // anywhere. It starts in a corner clear of the buttons.
        val floater = if (showing.size == 2) showing.first { it !== large } else null
        for (feed in remoteFeeds + remoteAvatars + selfFeed) feed.clipToOutline = feed === floater
        floater?.apply {
            val width = ((if (sideways) 150 else 112) * density).toInt()
            val height = ((if (sideways) 112 else 150) * density).toInt()
            val edge = (12 * density).toInt()
            val left = if (sideways && rotation == android.view.Surface.ROTATION_90) edge else roomAcross - width - edge
            val top = if (sideways) roomDown - height - edge else edge
            floatMinX = -left.toFloat()
            floatMaxX = (roomAcross - width - left).toFloat()
            floatMinY = -top.toFloat()
            floatMaxY = (roomDown - height - top).toFloat()
            floatX = floatX.coerceIn(floatMinX, floatMaxX)
            floatY = floatY.coerceIn(floatMinY, floatMaxY)
            layoutParams = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = left
                topMargin = top
            }
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) =
                    outline.setRoundRect(0, 0, view.width, view.height, 16 * density)
            }
            elevation = 6 * density
            tag = FLOAT_FRAME
        }
        for (feed in showing) {
            if (feed === large || feed === floater) continue
            // Sideways tiles stack downwards and the strip lies across; upright they run across.
            val width = if (feed === selfFeed) (if (sideways) tile else tile * 2) else tile
            val height = if (feed === selfFeed && sideways) tile / 2 else tile
            // Sideways, the grid takes the side the controls are not on.
            val left = if (rotation == android.view.Surface.ROTATION_270) roomAcross - x - width else x
            feed.visibility = View.VISIBLE
            feed.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = left
                topMargin = y
            }
            feed.translationX = smallFrameX
            feed.translationY = smallFrameY
            feed.elevation = 4 * density
            feed.tag = SMALL_FRAME
            if (sideways) y += height else x += width
        }
        // The settings button steps aside so that it never sits on top of a tile.
        val hasTiles = showing.size > 2
        val corner = (12 * density).toInt()
        (settingsButton.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = corner + if (hasTiles && !sideways) tile else 0
            leftMargin = corner + if (hasTiles && rotation == android.view.Surface.ROTATION_90) tile else 0
            marginStart = leftMargin
        }
        settingsButton.requestLayout()
        // The share button keeps its place beside it.
        val settingsAt = settingsButton.layoutParams as FrameLayout.LayoutParams
        topRowStart = settingsAt.leftMargin
        showTopRow()
        // More tiles than fit: the grid scrolls along its length when dragged. This is how far.
        val overflow = if (sideways) y - roomDown else x - roomAcross
        gridScrollLimit = -overflow.coerceAtLeast(0).toFloat()
        gridSideways = sideways
        smallFrameX = if (sideways) 0f else smallFrameX.coerceIn(gridScrollLimit, 0f)
        smallFrameY = if (sideways) smallFrameY.coerceIn(gridScrollLimit, 0f) else 0f
        for (feed in showing) {
            if (feed === large) continue
            feed.translationX = if (feed === floater) floatX else smallFrameX
            feed.translationY = if (feed === floater) floatY else smallFrameY
            // The small floating window has room for the large picture only.
            feed.visibility = if (floating) View.GONE else View.VISIBLE
        }
        selfFeed.alpha = if (videoPaused) 0.35f else 1f

        // Keep the tiles above the full-screen picture, and the controls above both.
        showing.filter { it !== large }.forEach { root.bringChildToFront(it) }
        // The settings card and the cover behind it go on top of everything, so a tap anywhere
        // outside the card lands on the cover and closes the settings.
        listOf(topBar, findViewById<View>(R.id.lockHint), aimMarker, controlBar, chatPanel, backButton, roomTitle, lockButton, shareButton, aimButton, spotsButton, lowPowerButton, roomsPanel, addRoomButton, setupScrim, settingsButton, setupPanel)
            .forEach { root.bringChildToFront(it) }
        previewPlaceholder.visibility = if (haveSelf) View.GONE else View.VISIBLE
        root.post { placeAimMarker() }
    }

    /** While a feed is a small tile, dragging it scrolls the grid and a tap makes it full screen. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun makeSmallFrameBehaviour(feed: View) {
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        feed.setOnTouchListener { view, event ->
            // This phone's own 360 picture, full screen: a drag turns the view, for everyone watching too.
            if (view === selfFeed && view.tag == null) {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        turnViewBy(event.x - downX, event.y - downY)
                        downX = event.x; downY = event.y
                    }
                }
                return@setOnTouchListener true
            }
            if (view.tag != SMALL_FRAME && view.tag != FLOAT_FRAME && view.tag != MINI_FRAME) return@setOnTouchListener false
            val mini = view.tag == MINI_FRAME // the whole call, small, over the full-screen chat
            val floats = view.tag == FLOAT_FRAME || mini
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = view.translationX; startY = view.translationY
                    moved = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (moved || dx * dx + dy * dy > slop * slop) {
                        moved = true
                        if (floats) {
                            // The floating picture goes anywhere, but stays wholly on screen.
                            val toX = (startX + dx).coerceIn(floatMinX, floatMaxX)
                            val toY = (startY + dy).coerceIn(floatMinY, floatMaxY)
                            if (mini) { miniX = toX; miniY = toY } else { floatX = toX; floatY = toY }
                            view.translationX = toX
                            view.translationY = toY
                            return@setOnTouchListener true
                        }
                        // The grid slides along its own length only, and no further than its ends.
                        smallFrameX = if (gridSideways) 0f else (startX + dx).coerceIn(gridScrollLimit, 0f)
                        smallFrameY = if (gridSideways) (startY + dy).coerceIn(gridScrollLimit, 0f) else 0f
                        for (tile in remoteFeeds + remoteAvatars + selfFeed) {
                            if (tile.tag == SMALL_FRAME) {
                                tile.translationX = smallFrameX
                                tile.translationY = smallFrameY
                            }
                        }
                    }
                }
                android.view.MotionEvent.ACTION_UP -> if (!moved) {
                    // A person shown without a picture has nothing to fill the screen with.
                    if (mini) setChatOverCall(false)
                    else if (view is FeedView) {
                        chosenLarge = view
                        arrangeFeeds()
                    }
                }
            }
            true
        }
    }

    /** Any touch brings the controls back; during a call they fade again after a few seconds. */
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (inputLock.swallowTouch()) return true
        // A touch outside the open settings card closes it (and does nothing else), whatever is
        // under the finger: the chat that fills the start screen included.
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN && setupPanel.visibility == View.VISIBLE) {
            val card = android.graphics.Rect()
            val button = android.graphics.Rect()
            setupPanel.getGlobalVisibleRect(card)
            settingsButton.getGlobalVisibleRect(button)
            val x = event.x.toInt()
            val y = event.y.toInt()
            if (!card.contains(x, y) && !button.contains(x, y)) {
                showSetup(false)
                closingChatTouch = true // the rest of this touch does nothing
                return true
            }
        }
        // A touch outside the open chat closes it (and does nothing else).
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN && chatPanel.visibility == View.VISIBLE && !chatFillsScreen) {
            val box = android.graphics.Rect()
            chatPanel.getGlobalVisibleRect(box)
            if (!box.contains(event.x.toInt(), event.y.toInt())) {
                showChat(false)
                closingChatTouch = true
                return true
            }
        }
        if (closingChatTouch) {
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP ||
                event.actionMasked == android.view.MotionEvent.ACTION_CANCEL
            ) {
                closingChatTouch = false
                showControls()
            }
            return true
        }
        if (event.actionMasked == android.view.MotionEvent.ACTION_UP) showControls()
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        inputLock.swallowKey(event) || super.dispatchKeyEvent(event)

    // region floating window

    /** True while the call is shown as a small floating window over other apps. */
    private var floating = false
    private val floatingCall by lazy {
        FloatingCall(this) { phase == Phase.STARTING_CALL || phase == Phase.IN_CALL }
    }

    /** The floating window's buttons follow the call: mute, camera on or off, and hang up. */
    private fun updateFloatingCall() {
        floatingCall.update(
            listOf(
                FloatingCall.Button(
                    if (microphoneMuted) R.drawable.ic_mic_off else R.drawable.ic_mic,
                    getString(if (microphoneMuted) R.string.unmute else R.string.mute),
                ) {
                    microphoneMuted = !microphoneMuted
                    applyCallToggles()
                },
                FloatingCall.Button(
                    if (videoPaused) R.drawable.ic_videocam_off else R.drawable.ic_videocam,
                    getString(if (videoPaused) R.string.video_on else R.string.video_off),
                ) {
                    videoPaused = !videoPaused
                    applyCallToggles()
                },
                FloatingCall.Button(R.drawable.ic_call_end, getString(R.string.stop_call)) {
                    resumeCallWhenReady = false
                    endCall("Call ended")
                },
            ),
        )
    }

    /** Leaving the app during a call (Home, or another app) shrinks the call instead of hiding it. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        floatingCall.enter()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // Closing the floating window (its cross, or dragging it away) ends the call; opening it
        // back up to the full screen does not. Closed is told apart by the screen being stopped.
        val closed = floating && !isInPictureInPictureMode &&
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        floating = isInPictureInPictureMode
        if (floating) setChatOverCall(false) // the window over other apps shows the call alone
        if (closed && (phase == Phase.STARTING_CALL || phase == Phase.IN_CALL)) {
            resumeCallWhenReady = false
            endCall("Call ended")
        }
        if (floating) {
            showChat(false)
            showSetup(false)
        }
        // Only the large picture fits: the buttons, status and small frames step aside.
        val shown = if (floating) View.GONE else View.VISIBLE
        topBar.visibility = shown
        controlBar.visibility = shown
        showTopRow()
        findViewById<View>(R.id.root).post {
            arrangeFeeds()
            showWaiting()
            if (!floating) showControls()
        }
    }

    // endregion

    /** The screen turns with the phone; held sideways, the wide 360 picture fits far better. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The corner the small frame was dragged to no longer means the same place.
        smallFrameX = 0f
        smallFrameY = 0f
        floatX = 0f
        floatY = 0f
        arrangeControls()
        arrangeFeeds()
    }

    /** Which way the phone is turned: 0 upright, 1 top to the left, 3 top to the right. */
    private fun screenRotation(): Int {
        @Suppress("DEPRECATION")
        return windowManager.defaultDisplay.rotation
    }

    /**
     * Keeps the round controls at the phone's own bottom edge, so they do not move under the
     * thumbs when the phone is turned: a row along the bottom when upright, a column down the
     * matching side when sideways, in the same physical order. Only the icons turn.
     */
    private fun arrangeControls() {
        // Outside a call the two green buttons sit in a row at the top right, whichever way the
        // phone is held, and the chat has the rest of the screen.
        val atTop = chatFillsScreen
        val rotation = screenRotation()
        val sideways = !atTop && (rotation == android.view.Surface.ROTATION_90 || rotation == android.view.Surface.ROTATION_270)
        // The buttons only fit down the short side of the screen if they sit closer together.
        val gap = ((if (sideways || atTop) 10 else 14) * resources.displayMetrics.density).toInt()
        val edge = (if (sideways) 20 else 36) * resources.displayMetrics.density
        val bar = controlBar as android.widget.LinearLayout

        // With the phone's top to the left, the upright row's left end is now at the bottom.
        val order = if (!atTop && rotation == android.view.Surface.ROTATION_90) controlButtons.reversed() else controlButtons
        bar.removeAllViews()
        bar.orientation = if (sideways) android.widget.LinearLayout.VERTICAL else android.widget.LinearLayout.HORIZONTAL
        order.forEachIndexed { index, button ->
            val params = button.layoutParams as android.widget.LinearLayout.LayoutParams
            val last = index == order.lastIndex
            params.marginEnd = if (sideways || last) 0 else gap
            params.bottomMargin = if (sideways && !last) gap else 0
            bar.addView(button, params)
        }
        bar.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            when {
                atTop -> Gravity.TOP or Gravity.END
                rotation == android.view.Surface.ROTATION_90 -> Gravity.END or Gravity.CENTER_VERTICAL
                rotation == android.view.Surface.ROTATION_270 -> Gravity.START or Gravity.CENTER_VERTICAL
                else -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            },
        ).apply {
            val density = resources.displayMetrics.density
            marginStart = edge.toInt()
            marginEnd = if (atTop) (12 * density).toInt() else edge.toInt()
            topMargin = if (atTop) (12 * density).toInt() else 0
            bottomMargin = if (sideways || atTop) 0 else edge.toInt()
        }
        // In the top row they are drawn a little smaller, to go with the buttons on the left.
        bar.post {
            bar.pivotX = bar.width.toFloat()
            bar.pivotY = 0f
            bar.scaleX = if (chatFillsScreen) 40f / 56f else 1f // the size of the buttons on the left
            bar.scaleY = bar.scaleX
        }

        layoutChat()
    }

    private fun showControls() {
        if (inputLock.locked || (chatPanel.visibility == View.VISIBLE && !chatFillsScreen)) return
        topBar.removeCallbacks(hideControls)
        setControlsHidden(false)
        val canHide = phase == Phase.IN_CALL && setupPanel.visibility != View.VISIBLE && !chatOverCall
        if (canHide) topBar.postDelayed(hideControls, CONTROLS_VISIBLE_MS)
    }

    private fun setControlsHidden(hidden: Boolean) {
        if (hidden == controlsHidden) return
        controlsHidden = hidden
        // The view-lock button is only there during a call.
        for (view in topRowButtons() + controlButtons) {
            if (chatFillsScreen && (view === muteButton || view === chatButton)) continue // not there outside a call
            view.animate().cancel()
            // A switched-off microphone or camera stays on show, so it is never forgotten.
            // So does the chat button while there is something unread. Nothing stays under the chat itself.
            val pinned = chatPanel.visibility != View.VISIBLE && (
                (view === muteButton && microphoneMuted) || (view === videoButton && videoPaused) ||
                    (view === chatButton && chatUnread > 0) || (view === aimButton && viewLocked)
                )
            if (hidden && !pinned) {
                // Invisible, not just transparent, so a hidden button cannot be pressed by accident.
                view.animate().alpha(0f).setDuration(CONTROLS_FADE_MS).withEndAction { view.visibility = View.INVISIBLE }
            } else {
                view.visibility = View.VISIBLE
                view.animate().alpha(1f).setDuration(CONTROLS_FADE_MS)
            }
        }
    }

    // endregion

    /**
     * The list in the settings of what the app needs allowed: each line says whether it is, and
     * a tap opens the page of the phone's settings where it is changed. Drawn again whenever the
     * settings open or the app comes back to the front, so it shows what was just changed.
     */
    /** Picks the picture shown beside this phone's messages (see "Profile pictures" in server/serve-viewer.js). */
    private val pickAvatar = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val url = chatUrl()
        if (uri != null && url != null) lifecycleScope.launch {
            val set = ChatFiles.setAvatar(this@MainActivity, url, uri)
            showNote(if (set) "Your picture is set. Others see it beside your messages." else "That picture could not be used.")
            if (set && setupPanel.visibility == View.VISIBLE) showPermissions() // shows the new picture
        }
    }

    private fun showPermissions() {
        val list = findViewById<android.widget.LinearLayout>(R.id.permissionsList)
        list.removeAllViews()
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val me = android.net.Uri.parse("package:$packageName")
        val appPage = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, me)
        fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        val notifications = (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).areNotificationsEnabled()
        val pip = (getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager).let {
            @Suppress("DEPRECATION")
            it.checkOpNoThrow(android.app.AppOpsManager.OPSTR_PICTURE_IN_PICTURE, android.os.Process.myUid(), packageName) == android.app.AppOpsManager.MODE_ALLOWED
        }
        val lines = listOf(
            Triple("Microphone", "to talk in a call and record voice messages", granted(Manifest.permission.RECORD_AUDIO)) to appPage,
            Triple("Camera", "to share your camera, send photos and scan codes", granted(Manifest.permission.CAMERA)) to appPage,
            Triple("Notifications", "to tell you about calls and messages", notifications) to
                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName),
            Triple("Picture-in-picture", "to keep a call in a small window", pip) to Intent("android.settings.PICTURE_IN_PICTURE_SETTINGS", me),
            Triple("Install updates", "to install a newer version of this app", packageManager.canRequestPackageInstalls()) to
                Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, me),
            // Optional, and off unless the owner switches it on: see RemoteControlService.
            Triple("Remote control", "optional: lets a person you allow tap on your shared screen", RemoteControlService.running != null) to
                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
        )
        // The frame for this person's picture: round, as others see it, or an outline of a person
        // until one is set. A tap chooses a picture.
        findViewById<android.widget.ImageView>(R.id.avatarFrame).apply {
            backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
            setImageResource(R.drawable.ic_person)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setOnClickListener { pickAvatar.launch("image/*") }
            val frame = this
            chatUrl()?.let { url ->
                lifecycleScope.launch {
                    val face = ChatFiles.avatar(url, Device.by(this@MainActivity)) ?: return@launch
                    frame.setPadding(0, 0, 0, 0)
                    frame.imageTintList = null
                    frame.setImageDrawable(androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(resources, face).apply { isCircular = true })
                }
            }
        }
        list.addView(TextView(this).apply {
            text = "Permissions"
            textSize = 13f
            setTextColor(Color.argb(0xB3, 0xFF, 0xFF, 0xFF))
            setPadding(dp(6), 0, 0, dp(4))
        })
        for ((line, page) in lines) {
            val (name, why, allowed) = line
            // The name and what it is for on the left; whether it is allowed at the right end.
            list.addView(android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(TextView(context).apply {
                    text = android.text.SpannableStringBuilder(name).apply {
                        val small = length
                        append("\n$why")
                        setSpan(android.text.style.RelativeSizeSpan(0.8f), small, length, 0)
                        setSpan(android.text.style.ForegroundColorSpan(Color.argb(0x99, 0xFF, 0xFF, 0xFF)), small, length, 0)
                    }
                    textSize = 15f
                    setTextColor(Color.WHITE)
                }, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(context).apply {
                    text = if (allowed) "Allowed" else "Not allowed"
                    textSize = 15f
                    setTextColor(if (allowed) Color.rgb(0x5C, 0xD6, 0x7A) else Color.rgb(0xFF, 0x9C, 0x94))
                    setPadding(dp(12), 0, 0, 0)
                })
                setBackgroundResource(R.drawable.pill_input)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                contentDescription = "$name: ${if (allowed) "allowed" else "not allowed"}. Opens the phone's settings."
                setOnClickListener {
                    // (A phone without that exact page shows the app's own settings page instead.)
                    runCatching { startActivity(page) }.onFailure { runCatching { startActivity(appPage) } }
                }
            }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the phone's settings, perhaps: the list shows what was changed there.
        if (setupPanel.visibility == View.VISIBLE) showPermissions()
        markRead()
    }

    /**
     * "Manage room", on the server's own network: the room's password, shared link, chat, people,
     * and deleting it. It is the server's admin page (which only answers there), opened for this
     * one room and drawn to sit in a card of the app.
     */
    private fun manageRoom(room: String) = adminCard("Manage room", "room=${java.net.URLEncoder.encode(room, "UTF-8")}")

    /** Opens the server's admin page in a card of the app, at the part [query] asks for. */
    private fun adminCard(title: String, query: String) {
        val page = adminPage(query, 300)
        val box = appDialog(title, null, listOf(page), listOf("Done" to { box: AppDialog -> box.dialog.dismiss() }))
        // Renamed or deleted there, perhaps: the list is asked for again.
        box.dialog.setOnDismissListener { page.destroy(); if (roomsShowing) checkServerNetwork() }
    }

    /**
     * The settings card's tabs. Admin, for the owner and admins, is the accounts only (approve,
     * rooms, admins, remove): the server's admin page, put in when the tab opens and taken out
     * again when it is left.
     */
    private fun showSettingsTab(admin: Boolean) {
        val adminTab = findViewById<TextView>(R.id.adminTab)
        val settingsTab = findViewById<TextView>(R.id.settingsTab)
        val body = findViewById<android.widget.FrameLayout>(R.id.adminBody)
        val mayAdmin = accountKey().isNotEmpty() && onServerNetwork
        val onAdmin = admin && mayAdmin
        adminTab.visibility = if (mayAdmin) View.VISIBLE else View.GONE
        settingsTab.alpha = if (onAdmin) 0.45f else 1f
        adminTab.alpha = if (onAdmin) 1f else 0.45f
        settingsTab.setOnClickListener { showSettingsTab(false) }
        adminTab.setOnClickListener { showSettingsTab(true) }
        findViewById<View>(R.id.settingsBody).visibility = if (onAdmin) View.GONE else View.VISIBLE
        body.visibility = if (onAdmin) View.VISIBLE else View.GONE
        if (onAdmin && body.childCount == 0) body.addView(adminPage("only=users", 230))
        if (!onAdmin) {
            (0 until body.childCount).forEach { (body.getChildAt(it) as? android.webkit.WebView)?.destroy() }
            body.removeAllViews()
        }
        setupPanel.scrollTo(0, 0)
    }

    /** The server's admin page at the part [query] asks for, as tall as fits with [roomDp] kept for what is around it. */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun adminPage(query: String, roomDp: Int): android.webkit.WebView {
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        return android.webkit.WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = android.webkit.WebViewClient()
            webChromeClient = android.webkit.WebChromeClient() // for the page's own questions
            setBackgroundColor(Color.TRANSPARENT)
            // As tall as fits, so the page scrolls inside the card.
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels - dp(roomDp)).coerceAtLeast(dp(240)),
            ).apply { bottomMargin = dp(12) }
            // The admin page sits beside the call page (under /call at the public address). It
            // asks the app for the signed-in account's key, which is what the server goes by.
            val key = accountKey()
            addJavascriptInterface(object { @android.webkit.JavascriptInterface fun key(): String = key }, "X6Admin")
            val server = serverInput.text.toString().trim()
            val admin = CallAddress.site(server) + if (CallAddress.isPublic(server)) "/call/admin" else "/admin"
            loadUrl("$admin?card=1&$query")
        }
    }

    private fun showSetup(show: Boolean) {
        if (show) showPermissions()
        findViewById<android.widget.Button>(R.id.signOutButton).apply {
            visibility = if (accountKey().isNotEmpty()) View.VISIBLE else View.GONE
            // Set here: the theme's button takes its tint from the app's own attribute and
            // ignores android:backgroundTint in the layout.
            backgroundTintList = ColorStateList.valueOf(Color.rgb(0xFF, 0x3B, 0x30))
            setOnClickListener { showSetup(false); signOut() }
        }
        // Opens on the Settings tab; closing takes the admin page out again.
        showSettingsTab(false)
        if (!show && setupPanel.visibility == View.VISIBLE) applyName()
        setupPanel.visibility = if (show) View.VISIBLE else View.GONE
        setupScrim.visibility = setupPanel.visibility
        // On top of everything, the chat that fills the start screen included.
        if (show) listOf(setupScrim, settingsButton, setupPanel).forEach { (it.parent as? android.view.ViewGroup)?.bringChildToFront(it) }
        closeSetupOnBack.isEnabled = show
        if (!show) {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(setupPanel.windowToken, 0)
            currentFocus?.clearFocus()
        }
        settingsButton.backgroundTintList = ColorStateList.valueOf(if (show) Color.WHITE else COLOR_CONTROL)
        settingsButton.imageTintList = ColorStateList.valueOf(if (show) Color.BLACK else Color.WHITE)
        showControls()
    }

    private fun inCallStatus(fps: Long?): String {
        val video = when {
            videoPaused -> "video off"
            fps != null -> "sending 360 video ($fps fps)"
            else -> "sending 360 video"
        }
        return "In call — $video" + if (microphoneMuted) ", microphone muted" else ""
    }

    /** Stops sending and returns to the ready state with [message] on screen. */
    private fun endCall(message: String) {
        linkDownJob?.cancel()
        callJob?.cancel()
        stopCallAudio()
        directCam?.stop()
        directCam = null
        babyCamWanted = false
        soundOff = false
        publisher?.soundOff = false
        publisher?.stop()
        if (phase == Phase.STARTING_CALL || phase == Phase.IN_CALL) setPhase(Phase.READY, message)
    }

    /** Stops listening for viewers and gives the phone's sound routing back. */
    private fun stopCallAudio() {
        // Cancel before the publisher is stopped: the listener must not outlive its connection.
        talkbackJob?.cancel()
        talkbackJob = null
        useSpeakerphone(false)
    }

    /**
     * A call is hands-free, so the far end plays on the loudspeaker. Call mode also turns on the
     * phone's echo cancelling, which keeps the viewer from hearing their own voice back.
     */
    private fun useSpeakerphone(on: Boolean) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (on == speakerphoneOn) return
        speakerphoneOn = on
        runCatching {
            audio.mode = if (on) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = audio.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (on && speaker != null) audio.setCommunicationDevice(speaker) else audio.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = on
            }
        }.onFailure { log("Could not switch the loudspeaker: ${it.message}") }
    }

    /** True if a TCP connection to the server opens within a few seconds. */
    private suspend fun canReach(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            Socket().use { it.connect(InetSocketAddress(host, port), SERVER_CHECK_TIMEOUT_MS) }
        }.isSuccess
    }

    // endregion
    // region teardown

    /** Stops the call, the preview and the camera session. Safe to call in any state. */
    private fun releaseEverything() {
        frameRateJob?.cancel()
        frameRateJob = null
        stopCallAudio()
        publisher?.stop()

        val device = camera
        camera = null

        if (device != null) {
            runCatching { device.unregisterDisconnectListener(disconnectListener) }
            runCatching {
                device.preview.unregisterCameraStreamListener(streamListener)
                device.preview.setPipeline(null)
                device.preview.stopStream()
            }
        }

        previewView?.let { view ->
            releaseSdkRenderThread(view)
            runCatching {
                view.setListener(null)
                view.destroy()
            }
            previewContainer.removeView(view)
        }
        previewView = null
        previewParams = null
        previewPlaceholder.visibility = View.VISIBLE

        // Only after the player is gone: it was still drawing onto the publisher's surface.
        publisher?.onStateChange = null
        remoteHasVideo.fill(false)
        chosenLarge = null
        selfFeed.stop()
        remoteFeeds.forEach { it.stop() }
        runCatching { publisher?.release() }
        publisher = null
        arrangeFeeds()

        // release() also tells the camera the session is over.
        if (device != null) runCatching { device.release() }
    }

    /**
     * Works around a deadlock in the Insta360 SDK (seen in 2.3.2).
     *
     * If the camera stops sending before any gyro data has arrived, the SDK's render thread waits
     * on an internal lock ("waitFeedGyroDataLock") that only gyro data or a finished teardown
     * releases. `destroy()` in turn waits for that render thread, so the app freezes for good.
     * Waking the lock first lets the render thread carry on and the teardown finish. The SDK
     * offers no public way to do this, hence the reflection; if its internals change, this does
     * nothing and says so in the log.
     */
    private fun releaseSdkRenderThread(view: InstaCapturePlayerView) {
        runCatching {
            val player = fieldValues(view).firstOrNull { it.javaClass.name.endsWith(".CapturePlayerView") }
                ?: (0 until view.childCount).map { view.getChildAt(it) }
                    .firstOrNull { it.javaClass.name.endsWith(".CapturePlayerView") }
                ?: error("player not found")
            val render = fieldValues(player).firstOrNull { it.javaClass.name.endsWith("CameraPreviewerSessionRender") }
                ?: return // nothing is rendering yet, so nothing can be stuck
            val lockField = generateSequence<Class<*>>(render.javaClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .first { it.name == "waitFeedGyroDataLock" }
            lockField.isAccessible = true
            val lock = lockField.get(render) ?: return
            synchronized(lock) { (lock as Object).notifyAll() }
            android.util.Log.d(TAG, "SDK render thread woken before teardown")
        }.onFailure { log("Could not check the SDK's render thread: ${it.message}") }
    }

    /** The non-null values of every field of [target], including inherited ones. */
    private fun fieldValues(target: Any): List<Any> =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .takeWhile { it.name.startsWith("com.arashivision") }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .mapNotNull { field -> runCatching { field.isAccessible = true; field.get(target) }.getOrNull() }
            .toList()

    // endregion
    // region UI helpers

    private fun setPhase(newPhase: Phase, message: String) {
        phase = newPhase
        if (newPhase != Phase.IN_CALL && newPhase != Phase.STARTING_CALL) remotePresent.fill(false)
        render(message)
        showWaiting()
        updateFloatingCall()
        // The view lock is for a call with the 360 camera; a new call starts unlocked.
        val inCall = newPhase == Phase.IN_CALL || newPhase == Phase.STARTING_CALL
        if (!inCall && followingMovement) setFollowingMovement(false)
        arrangeFeeds() // this phone's own picture comes with the call and goes with it
        if (!inCall && viewLocked) {
            viewLocked = false
            aimButton.backgroundTintList = ColorStateList.valueOf(COLOR_CONTROL)
            aimButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
            aimButton.setImageResource(R.drawable.ic_view_360)
        }
        placeAimMarker()
        showForPhase()
    }

    /** Who else is in the call, by place; someone talking without a camera counts too. */
    private val remotePresent = BooleanArray(PLACES)

    /** How many other devices are in the call, watchers included, as the server last counted. */
    @Volatile
    private var othersInCall = 0

    /** A name for each other device in the call, as the server last said; null from a server too old to say. */
    @Volatile
    private var othersHere: List<String>? = null

    /**
     * While a call is up and nobody else has joined, says so over this phone's own picture; and all
     * through a call, a line under the top buttons says who else is in the room ("With Ben, Anna
     * +2") or that nobody is ("Only you").
     */
    private fun showWaiting() {
        val alone = phase == Phase.IN_CALL && remotePresent.none { it } && othersInCall == 0 && !chatOverCall
        findViewById<View>(R.id.waitingText).visibility = if (alone) View.VISIBLE else View.GONE
        showWhoHere()
    }

    /**
     * The room's button: its name and, on the room's chat screen, a small person and how many
     * people have the room open (its chat, or the call), this phone included: 1 is "only you".
     * The names are in the card the button opens. Not in a call, where the tiles show who is there.
     */
    private fun showWhoHere() {
        val title = roomTitleOf(roomInput.text.toString().trim())
        val others = othersHere
        if (others == null || !outsideCall()) { roomTitle.text = title; return }
        val green = Color.rgb(0x7F, 0xE3, 0x9A)
        val colour = if (others.isEmpty()) Color.argb(0xB3, 0xFF, 0xFF, 0xFF) else green
        val size = (16 * resources.displayMetrics.density).toInt()
        val person = getDrawable(R.drawable.ic_person)!!.mutate().apply { setTint(colour); setBounds(0, 0, size, size) }
        roomTitle.text = android.text.SpannableStringBuilder("$title   ").apply {
            append("\u00A0", android.text.style.ImageSpan(person, android.text.style.ImageSpan.ALIGN_BASELINE), 0)
            append("${others.size + 1}", android.text.style.ForegroundColorSpan(colour), 0)
        }
    }

    /** How many accounts are waiting for an admin to approve them, as the server last said (0 for anyone else). */
    private var waitingAccounts = 0

    /** A red dot on the settings button, and a count on its Admin tab, while accounts wait to be approved. */
    private fun showWaitingAccounts() {
        settingsButton.foreground = if (waitingAccounts > 0) object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xFF, 0x3B, 0x30) }
            override fun draw(canvas: android.graphics.Canvas) {
                val r = 5 * resources.displayMetrics.density
                canvas.drawCircle(bounds.right - r, bounds.top + r, r, paint)
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(filter: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        } else null
        findViewById<TextView>(R.id.adminTab).text = if (waitingAccounts > 0) "Admin ($waitingAccounts)" else "Admin"
    }

    private fun render(message: String) {
        log(message)
        // No standing title or status: a message appears briefly when there is news, and a call
        // that is simply running says nothing.
        statusText.removeCallbacks(hideStatus)
        statusText.text = message
        if (message.isBlank() || phase == Phase.IN_CALL) {
            statusText.visibility = View.GONE
        } else {
            statusText.visibility = View.VISIBLE
            statusText.postDelayed(hideStatus, STATUS_VISIBLE_MS)
        }

        val inCall = phase == Phase.STARTING_CALL || phase == Phase.IN_CALL
        callButton.isEnabled = phase == Phase.DISCONNECTED || phase == Phase.READY || inCall
        callButton.alpha = if (callButton.isEnabled) 1f else 0.4f
        callButton.setImageResource(if (inCall) R.drawable.ic_call_end else R.drawable.ic_call)
        callButton.backgroundTintList = ColorStateList.valueOf(if (inCall) COLOR_END_CALL else COLOR_START_CALL)
        callButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
        callButton.contentDescription = getString(if (inCall) R.string.stop_call else R.string.start_call)
        // Once a call is going the picture matters, not the settings.
        if (phase == Phase.STARTING_CALL) showSetup(false)
        // A change of state is worth seeing, so it brings the controls and status back.
        showControls()

        val editable = phase == Phase.DISCONNECTED || phase == Phase.READY
        serverInput.isEnabled = editable
        roomInput.isEnabled = editable
        // The picture size is set when the camera connects.
        resolutionSpinner.isEnabled = phase == Phase.DISCONNECTED
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private fun log(message: String) {
        android.util.Log.d(TAG, message)
        if (message.isNotBlank()) CrashReports.note(message)
        logText.append("${timeFormat.format(Date())}  $message\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** The SDK and WebRTC report from their own threads; the on-screen log needs the main one. */
    private fun logFromAnyThread(message: String) = runOnUiThread { log(message) }

    // endregion

    private companion object {
        const val TAG = "X6Call"
        const val ACTION_USB_PERMISSION = "app.x6call.USB_PERMISSION"
        const val CONNECT_ATTEMPTS = 3
        const val CONNECT_RETRY_DELAY_MS = 1500L
        const val LENS_SWITCH_CHECKS = 8
        const val LENS_SWITCH_CHECK_DELAY_MS = 500L
        /** A colour per place, for the tile of someone without a picture. The same list as PLACE_COLORS in viewer/index.html. */
        val PLACE_COLORS = intArrayOf(
            0xFF0A84FF.toInt(), 0xFF30A46C.toInt(), 0xFFE5484D.toInt(), 0xFFF08C00.toInt(), 0xFF8E4EC6.toInt(), 0xFF12A594.toInt(),
        )
        const val SMALL_FRAME = "small"
        const val FLOAT_FRAME = "float"
        const val MINI_FRAME = "mini"
        const val CONTROLS_VISIBLE_MS = 4000L
        const val STATUS_VISIBLE_MS = 6000L
        const val CONTROLS_FADE_MS = 250L
        val COLOR_CONTROL = Color.argb(0x4D, 0xFF, 0xFF, 0xFF)
        val COLOR_START_CALL = Color.rgb(0x31, 0xA2, 0x4C)
        val COLOR_END_CALL = Color.rgb(0xF0, 0x28, 0x49)
        val COLOR_UNREAD = Color.rgb(0x0A, 0x84, 0xFF)
        /** What the like button sends. Must match LIKE in viewer/index.html. */
        const val LIKE = "\uD83D\uDC4D"
        /** The likes a room's button can be set to, with their names. Must match LIKES in viewer/index.html. */
        val LIKES = listOf(LIKE, "\u2764\uFE0F", "\uD83D\uDC4E", "\uD83D\uDC94")
        val LIKE_NAMES = listOf("Thumbs up", "Heart", "Thumbs down", "Broken heart")
        /** The reactions a message can be given, in the order offered. Must match REACTIONS in viewer/index.html. */
        val REACTIONS = listOf("\u2764\uFE0F", "\uD83D\uDE06", "\uD83D\uDE2E", "\uD83D\uDE22", "\uD83D\uDE21", LIKE)
        val REACTION_NAMES = listOf("Love", "Laugh", "Wow", "Sad", "Angry", "Like")
        const val LIKE_TEXT_SP = 40f
        /** The folder in the app's cache that a downloaded update waits in (see res/xml/photo_paths.xml). */
        const val UPDATE_FOLDER = "update"
        /** After a lull this long the time is shown above the next message; otherwise only on a tap. */
        const val STAMP_GAP_MS = 60 * 60 * 1000L
        /** Videos in the chat up to this size are fetched without being asked for (as in the web page). */
        const val VIDEO_SHOWN_MAX = 30L * 1024 * 1024
        /** Holding the like grows it to this many times its size, over this long, and then it pops. */
        const val LIKE_MAX_SIZE = 3f
        const val LIKE_GROW_MS = 1800L
        const val LIKE_SHAKE_MS = 900L
        /** How many other people can be in a call. Must match PLACES in viewer/index.html. */
        const val PLACES = 6
        /** How the notices of someone coming and going end (see tidyComings). */
        val COMINGS = listOf("joined the room", "left the room", "is back in the room")
        val RECORDINGS = listOf("started recording the call", "stopped recording")
        const val RENAMED = " is now called "
        /** Person 3 in room "x6" sends to "x6-p3". Must match PLACE_SUFFIX in viewer/index.html. */
        const val PLACE_SUFFIX = "-p"
        const val SERVER_CHECK_TIMEOUT_MS = 3000
        const val CALL_START_TIMEOUT_MS = 15_000L
        /** The sharp picture's place on the media server; the page uses the same (SHARP_SUFFIX). */
        const val SHARP_SUFFIX = "-v1"
        /** Fitting the 360 picture to the connection: how often to look, and when to change size. */
        const val FIT_CHECK_MS = 2_000L
        const val STEP_DOWN_BELOW = 0.6   // of the current size's data rate
        const val STEP_UP_ABOVE = 0.85    // of the next size's data rate
        const val GOOD_CHECKS_TO_STEP_UP = 3
        /** The whole 360 picture while the sharp one goes out as well: its width (it is twice as wide as tall) and data rate. */
        const val PREVIEW_360_WIDTH = 960
        const val PREVIEW_360_BPS = 700_000
        /** How long an interrupted connection may take to heal by itself before it is replaced. */
        const val LINK_DOWN_GRACE_MS = 5_000L
        /** After a drop, how long to keep trying to reconnect, and how long to wait between tries. */
        const val RECONNECT_FOR_MS = 90_000L
        const val RECONNECT_EVERY_MS = 3_000L
        const val FRAME_RATE_INTERVAL_MS = 2000L
        const val STALLED_CHECKS_BEFORE_RECONNECT = 2
        const val HEALTHY_CHECKS_TO_RESET = 5
        const val MAX_STALL_RECONNECTS = 3
        const val RECONNECT_PAUSE_MS = 1500L
    }
}
