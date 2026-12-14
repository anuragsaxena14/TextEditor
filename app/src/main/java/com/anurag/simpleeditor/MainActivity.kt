package com.anurag.simpleeditor

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.view.ActionMode
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import javax.crypto.AEADBadTagException

class MainActivity : Activity() {

    private lateinit var editor: EditText
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var matchCase: CheckBox
    private lateinit var matchInfo: TextView

    // ---- File state ----
    private var currentUri: Uri? = null
    private var fileName = DEFAULT_NAME
    private var dirty = false
    private var loading = false              // true while text is set programmatically
    private var afterSaveAction: (() -> Unit)? = null
    private var pickerOpen = false           // our own file picker is on screen
    private var canWrite = true              // false when another app gave us read-only access

    // ---- Encryption state ----
    // The key exists only in memory while an encrypted file is open; wiped on lock.
    private var vaultKey: ByteArray? = null
    private var vaultSalt: ByteArray? = null
    private var vaultIterations = VaultCrypto.ITERATIONS
    private val isVault get() = vaultKey != null
    private var lockedUri: Uri? = null       // encrypted file waiting to be unlocked
    private val isLocked get() = lockedUri != null && !isVault
    private var pendingEncrypt: PendingEncrypt? = null
    private var unlockPromptShowing = false

    private class PendingEncrypt(val originalUri: Uri?, val originalName: String)

    /** Saving by "new copy, then delete the old one" for storage that can't overwrite. */
    private class PendingReplace(
        val oldUri: Uri,
        val oldName: String,
        val onSuccess: (() -> Unit)?,
        val onCancel: (() -> Unit)?
    )
    private var pendingReplace: PendingReplace? = null
    private var replaceConfirmedFor: Uri? = null   // don't re-explain for the same file

    /** The storage refused every mode that can safely replace an existing file. */
    private class ReplaceNotSupportedException(msg: String) : IOException(msg)

    /** Written, but reading it back didn't match (some cloud apps misbehave on overwrite). */
    private class VerifyFailedException(msg: String) : IOException(msg)

    private fun needsReplace(e: Exception) =
        e is ReplaceNotSupportedException || e is VerifyFailedException || e is SecurityException

    // ---- Timers & clipboard ----
    private val handler = Handler(Looper.getMainLooper())
    private val idleLock = Runnable {
        if (pickerOpen) resetIdleTimer()
        else if (isVault) { lock(); toast("Locked after inactivity") }
    }
    private val clearClipboard = Runnable { wipeClipboard() }
    private lateinit var clipboard: ClipboardManager
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { onClipChanged() }
    private var lastSensitiveSet = 0L

    // ---- Search state ----
    private var matches: List<Int> = emptyList()
    private var matchIndex = -1
    private var queryLength = 0
    private var searchStale = true
    private val highlightSpans = mutableListOf<BackgroundColorSpan>()
    private var currentSpan: BackgroundColorSpan? = null
    private val highlightColor = Color.parseColor("#66FFEB3B")
    private val currentColor = Color.parseColor("#FFFF9800")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Block screenshots, screen recording and the recent-apps preview.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)

        editor = findViewById(R.id.editor)
        searchBar = findViewById(R.id.searchBar)
        searchInput = findViewById(R.id.searchInput)
        matchCase = findViewById(R.id.matchCase)
        matchInfo = findViewById(R.id.matchInfo)

        // Ask keyboards not to learn from what is typed here ("incognito" mode in Gboard etc.)
        editor.imeOptions = editor.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        searchInput.imeOptions = searchInput.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        // In encrypted files, hide Share / Translate / web-search from the selection menu.
        editor.customSelectionActionModeCallback = selectionFilter

        clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.addPrimaryClipChangedListener(clipListener)

        editor.addTextChangedListener(object : SimpleWatcher() {
            override fun afterTextChanged(s: Editable?) {
                if (loading) return
                resetIdleTimer()
                if (!dirty) {
                    dirty = true
                    updateTitle()
                }
                if (!searchStale) {
                    clearHighlights()
                    searchStale = true
                    matchInfo.text = ""
                }
            }
        })

        searchInput.addTextChangedListener(object : SimpleWatcher() {
            override fun afterTextChanged(s: Editable?) {
                runSearch()
                goToNearest()
            }
        })
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                findNext(); true
            } else false
        }
        matchCase.setOnCheckedChangeListener { _, _ ->
            runSearch()
            goToNearest()
        }
        findViewById<ImageButton>(R.id.nextBtn).setOnClickListener { findNext() }
        findViewById<ImageButton>(R.id.prevBtn).setOnClickListener { findPrev() }
        findViewById<ImageButton>(R.id.closeBtn).setOnClickListener { hideSearch() }

        if (savedInstanceState == null) handleIncomingIntent(intent)
        updateTitle()
    }

    override fun onResume() {
        super.onResume()
        if (isLocked && !unlockPromptShowing && !pickerOpen) unlock()
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app (home, app switch, screen off) locks an encrypted file.
        if (isVault && !pickerOpen) lock()
    }

    override fun onDestroy() {
        clipboard.removePrimaryClipChangedListener(clipListener)
        handler.removeCallbacks(idleLock)
        // clearClipboard stays scheduled on purpose, so a copied secret is still wiped.
        wipeKey()
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        resetIdleTimer()
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        resetIdleTimer()
        return super.dispatchKeyEvent(event)
    }

    // ---------- Saved state (never contains decrypted text) ----------

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val lockTarget = if (isVault) currentUri else lockedUri
        if (lockTarget != null) {
            outState.putString(KEY_LOCKED_URI, lockTarget.toString())
            outState.putString(KEY_NAME, fileName)
        } else {
            outState.putString(KEY_URI, currentUri?.toString())
            outState.putString(KEY_NAME, fileName)
            outState.putBoolean(KEY_DIRTY, dirty)
        }
    }

    override fun onRestoreInstanceState(state: Bundle) {
        loading = true
        super.onRestoreInstanceState(state)
        loading = false
        val locked = state.getString(KEY_LOCKED_URI)
        fileName = state.getString(KEY_NAME) ?: DEFAULT_NAME
        if (locked != null) {
            lockedUri = Uri.parse(locked)
            currentUri = null
            dirty = false
            setEditorText("")
            showLockedUi()
        } else {
            currentUri = state.getString(KEY_URI)?.let(Uri::parse)
            dirty = state.getBoolean(KEY_DIRTY)
        }
        updateTitle()
    }

    private fun handleIncomingIntent(i: Intent?) {
        val uri = i?.data ?: return
        if (i.action == Intent.ACTION_VIEW || i.action == Intent.ACTION_EDIT) loadFile(uri)
    }

    // ---------- Menu & shortcuts ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_lock).isVisible = isVault
        menu.findItem(R.id.action_unlock).isVisible = isLocked
        menu.findItem(R.id.action_find).isVisible = !isLocked
        menu.findItem(R.id.action_save).isVisible = !isLocked
        menu.findItem(R.id.action_save_as).isVisible = !isLocked
        menu.findItem(R.id.action_encrypt).isVisible = !isVault && !isLocked
        menu.findItem(R.id.action_change_password).isVisible = isVault
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_find -> showSearch()
            R.id.action_save -> save()
            R.id.action_save_as -> saveAs()
            R.id.action_open -> confirmDiscard { openPicker() }
            R.id.action_new -> confirmDiscard { newFile() }
            R.id.action_new_encrypted -> confirmDiscard { newFile(); startEncryptFlow(null) }
            R.id.action_encrypt -> startEncryptFlow(currentUri)
            R.id.action_lock -> lock()
            R.id.action_unlock -> unlock()
            R.id.action_change_password -> changePassword()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed && !isLocked) {
            when (keyCode) {
                KeyEvent.KEYCODE_F -> { showSearch(); return true }
                KeyEvent.KEYCODE_S -> { save(); return true }
                KeyEvent.KEYCODE_O -> { confirmDiscard { openPicker() }; return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (searchBar.visibility == View.VISIBLE) {
            hideSearch()
            return
        }
        confirmDiscard { finish() }
    }

    // ---------- Opening & saving ----------

    private fun confirmDiscard(action: () -> Unit) {
        if (!dirty) {
            action(); return
        }
        secure(
            AlertDialog.Builder(this)
                .setTitle("Unsaved changes")
                .setMessage("Save changes to $fileName?")
                .setPositiveButton("Save") { _, _ ->
                    afterSaveAction = action
                    save()
                }
                .setNegativeButton("Discard") { _, _ ->
                    currentUri?.let { draftDelete(it) }
                    action()
                }
                .setNeutralButton("Cancel", null)
                .show()
        )
    }

    private fun newFile() {
        wipeKey()
        setEditorText("")
        currentUri = null
        canWrite = true
        lockedUri = null
        fileName = DEFAULT_NAME
        dirty = false
        showUnlockedUi()
        resetSearch()
        updateTitle()
    }

    private fun openPicker() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        pickerOpen = true
        startActivityForResult(i, REQ_OPEN)
    }

    private fun saveAs() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (isVault) "application/octet-stream" else "text/plain"
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        pickerOpen = true
        startActivityForResult(i, REQ_SAVE_AS)
    }

    private fun save() {
        if (isLocked) return
        val uri = currentUri
        if (uri == null) {
            saveAs(); return
        }
        if (!canWrite) {
            offerReplace(uri); return
        }
        if (isVault) draftSave(uri)     // encrypted safety copy in case the write goes wrong
        try {
            writeVerified(uri, fresh = false)
            draftDelete(uri)
            markSaved()
        } catch (e: Exception) {
            if (needsReplace(e)) {
                offerReplace(uri)
            } else {
                afterSaveAction = null
                showSaveError(e)
            }
        }
    }

    /** Explains (once per file) and then saves via "new copy + delete old". */
    private fun offerReplace(
        oldUri: Uri,
        onSuccess: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) {
        if (replaceConfirmedFor == oldUri) {
            startReplace(oldUri, onSuccess, onCancel); return
        }
        secure(
            AlertDialog.Builder(this)
                .setTitle("Save as a new copy?")
                .setMessage(
                    "Where this file is stored (for example Proton Drive or Google Drive), " +
                        "apps aren't allowed to overwrite existing files.\n\n" +
                        "The app can save your changes as a new file in the same folder, check it, " +
                        "then delete the old file and give the new one its name.\n\n" +
                        "On the next screen, just tap Save."
                )
                .setPositiveButton("Continue") { _, _ -> startReplace(oldUri, onSuccess, onCancel) }
                .setNegativeButton("Cancel") { _, _ ->
                    afterSaveAction = null
                    onCancel?.invoke()
                }
                .setCancelable(false)
                .show()
        )
    }

    private fun startReplace(oldUri: Uri, onSuccess: (() -> Unit)?, onCancel: (() -> Unit)?) {
        if (currentUri != oldUri) {               // e.g. the file got locked meanwhile
            toast("Not saved. Unlock the file and save again.")
            afterSaveAction = null
            return
        }
        pendingReplace = PendingReplace(oldUri, fileName, onSuccess, onCancel)
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (isVault) "application/octet-stream" else "text/plain"
            putExtra(Intent.EXTRA_TITLE, fileName)
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, oldUri)   // open in the same folder
        }
        pickerOpen = true
        startActivityForResult(i, REQ_REPLACE)
    }

    private fun finishReplace(newUri: Uri) {
        val p = pendingReplace ?: return
        pendingReplace = null
        keepPermission(newUri)
        if (currentUri != p.oldUri) {
            // The document changed or got locked while the picker was open: never write
            // whatever is on screen now over it, and never delete the original.
            deleteQuietly(newUri)
            afterSaveAction = null
            toast("Not saved. Unlock the file and save again.")
            return
        }
        if (newUri == p.oldUri) {
            // Shouldn't happen (the picker creates a new file), but never delete what we just wrote.
            if (writeTo(newUri)) { p.onSuccess?.invoke(); markSaved() } else p.onCancel?.invoke()
            return
        }
        try {
            writeVerified(newUri, fresh = true)
        } catch (e: Exception) {
            deleteQuietly(newUri)                 // remove the half-made copy; old file untouched
            afterSaveAction = null
            p.onCancel?.invoke()
            showSaveError(e)
            return
        }

        // New copy is written and verified. Only now remove the old one.
        val deleted = deleteQuietly(p.oldUri)
        var finalUri = newUri
        if (deleted) {
            releasePermission(p.oldUri)
            if (queryName(newUri) != p.oldName) {
                try {
                    DocumentsContract.renameDocument(contentResolver, newUri, p.oldName)?.let {
                        finalUri = it
                        keepPermission(it)
                    }
                } catch (_: Exception) { /* storage doesn't support renaming; keep new name */ }
            }
        }
        draftDelete(p.oldUri)
        draftDelete(newUri)
        currentUri = finalUri
        canWrite = true
        fileName = queryName(finalUri) ?: p.oldName
        replaceConfirmedFor = finalUri
        p.onSuccess?.invoke()
        markSaved()

        if (!deleted) {
            secure(
                AlertDialog.Builder(this)
                    .setTitle("Saved, but the old copy is still there")
                    .setMessage(
                        "Your changes are saved in \"$fileName\". The older \"${p.oldName}\" couldn't be " +
                            "deleted from here. " + (if (isVault) "Both are encrypted, but " else "") +
                            "delete the old one yourself so you don't open it by mistake."
                    )
                    .setPositiveButton("OK", null)
                    .show()
            )
        } else if (fileName != p.oldName) {
            toast("Saved as \"$fileName\" (this storage can't rename files)")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        pickerOpen = false
        resetIdleTimer()
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            afterSaveAction = null
            pendingReplace?.let { p ->
                pendingReplace = null
                p.onCancel?.invoke()
                toast("Not saved")
            }
            pendingEncrypt?.let { p ->
                // Encryption was cancelled: go back to the unencrypted document.
                pendingEncrypt = null
                wipeKey()
                fileName = p.originalName
                updateTitle()
                toast("Encryption cancelled")
            }
            return
        }
        when (requestCode) {
            REQ_OPEN -> {
                keepPermission(uri)
                loadFile(uri)
            }
            REQ_REPLACE -> finishReplace(uri)
            REQ_SAVE_AS -> {
                keepPermission(uri)
                val p = pendingEncrypt
                pendingEncrypt = null
                if (writeTo(uri, fresh = true)) {
                    currentUri = uri
                    canWrite = true
                    fileName = queryName(uri) ?: fileName
                    markSaved()
                    if (p?.originalUri != null && p.originalUri != uri) {
                        offerDeleteOriginal(p.originalUri, p.originalName)
                    }
                } else {
                    afterSaveAction = null
                    if (p != null) {
                        wipeKey()
                        fileName = p.originalName
                        updateTitle()
                    }
                }
            }
        }
    }

    private fun loadFile(uri: Uri) {
        val size = querySize(uri)
        if (size != null && size > MAX_BYTES) {
            toast("File is too large (limit is 2 MB)")
            return
        }
        val data = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException("Cannot open file")
        } catch (e: Exception) {
            toast("Could not open file: ${e.message}")
            return
        }

        if (VaultCrypto.isEncrypted(data)) {
            openEncrypted(uri, data)
        } else {
            wipeKey()
            showLoaded(uri, data.toString(Charsets.UTF_8))
        }
    }

    private fun openEncrypted(uri: Uri, data: ByteArray) {
        val name = queryName(uri) ?: "file"
        promptPassword("Unlock $name") { pw ->
            runInBackground("Unlocking…", work = {
                try {
                    val h = VaultCrypto.readHeader(data)
                    val key = VaultCrypto.deriveKey(pw, h.salt, h.iterations)
                    try {
                        Triple(key, h, VaultCrypto.decrypt(data, key))
                    } catch (e: Exception) {
                        key.fill(0); throw e
                    }
                } finally {
                    pw.fill('\u0000')
                }
            }, done = { (key, h, plain) ->
                val text = String(plain, Charsets.UTF_8)
                plain.fill(0)
                wipeKey()
                setVault(key, h.salt, h.iterations)
                showLoaded(uri, text)
                offerDraftRestore(uri)
            }, failed = { e ->
                if (e is AEADBadTagException) {
                    toast("Wrong password, or the file is damaged")
                    openEncrypted(uri, data)          // ask again
                } else {
                    toast("Could not unlock: ${e.message}")
                }
            })
        }
    }

    private fun showLoaded(uri: Uri, text: String) {
        setEditorText(text)
        editor.setSelection(0)
        currentUri = uri
        canWrite = hasWriteAccess(uri)
        lockedUri = null
        fileName = queryName(uri) ?: DEFAULT_NAME
        dirty = false
        showUnlockedUi()
        resetSearch()
        updateTitle()
        if (!canWrite) {
            secure(
                AlertDialog.Builder(this)
                    .setTitle("Opened read-only")
                    .setMessage(
                        "The app that opened this file only allowed reading it. When you save, " +
                            "the app will offer to save a new copy instead.\n\nFor normal saving, " +
                            "open the file with ⋮ → Open… in this app."
                    )
                    .setPositiveButton("OK", null)
                    .show()
            )
        }
        if (searchBar.visibility == View.VISIBLE) {
            runSearch()
            goToNearest()
        }
    }

    /**
     * Writes the editor content to [uri] and proves it worked. Throws on any problem.
     *  1. Encrypted: encrypts and checks the result decrypts back to the same text.
     *  2. Writes.
     *  3. Reads the file back: encrypted files must decrypt to exactly the text,
     *     plain files must match byte for byte.
     */
    private fun writeVerified(uri: Uri, fresh: Boolean) {
        val plain = editor.text.toString().toByteArray(Charsets.UTF_8)
        try {
            val key = vaultKey
            val salt = vaultSalt
            val bytes = if (key != null && salt != null) {
                val enc = VaultCrypto.encrypt(plain, key, salt, vaultIterations)
                if (!decryptsTo(enc, key, plain)) {
                    throw GeneralSecurityException("Encryption self-check failed; nothing was written")
                }
                enc
            } else {
                plain.copyOf()
            }

            openForWrite(uri, fresh).use { it.write(bytes) }

            val back = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException("Couldn't read the file back to check it")
            val ok = if (key != null) decryptsTo(back, key, plain) else back.contentEquals(bytes)
            if (!ok) {
                throw VerifyFailedException(
                    "The saved file didn't check out. " +
                        if (key != null) "Your text is kept safely (encrypted) inside the app; try Save as…" else "Try Save as…"
                )
            }
        } finally {
            plain.fill(0)
        }
    }

    private fun decryptsTo(data: ByteArray, key: ByteArray, plain: ByteArray): Boolean = try {
        val d = VaultCrypto.decrypt(data, key)
        val same = d.contentEquals(plain)
        d.fill(0)
        same
    } catch (e: Exception) {
        false
    }

    /** Write that reports its own errors. Returns true on success. */
    private fun writeTo(uri: Uri, quiet: Boolean = false, fresh: Boolean = false): Boolean {
        return try {
            writeVerified(uri, fresh)
            true
        } catch (e: Exception) {
            if (e is SecurityException) canWrite = false
            if (!quiet) showSaveError(e)
            false
        }
    }

    private fun showSaveError(e: Exception) {
        val msg = if (e is SecurityException) {
            "This app wasn't given permission to change this file. Use Save elsewhere…"
        } else {
            e.message ?: e.toString()
        }
        secure(
            AlertDialog.Builder(this)
                .setTitle("Save failed")
                .setMessage(msg)
                .setPositiveButton("Save elsewhere…") { _, _ -> saveAs() }
                .setNegativeButton("OK", null)
                .show()
        )
    }

    private fun deleteQuietly(uri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(contentResolver, uri)
    } catch (e: Exception) {
        false
    }

    private fun releasePermission(uri: Uri) {
        try {
            contentResolver.releasePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) { }
    }

    private fun markSaved() {
        dirty = false
        updateTitle()
        toast(if (isVault) "Saved (encrypted)" else "Saved")
        val next = afterSaveAction
        afterSaveAction = null
        next?.invoke()
    }

    private fun keepPermission(uri: Uri) {
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, rw)
        } catch (e: Exception) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) { /* temporary access only; fine */ }
        }
    }

    /**
     * Opens [uri] for writing in a mode that is guaranteed to replace the old
     * content completely. Cloud providers (Google Drive, Proton Drive…) differ
     * in which modes they accept, so a few safe ones are tried in turn.
     * Plain "w" may leave old bytes at the end of a file. Encrypted files record
     * their own length, so leftovers are ignored (and the save is verified);
     * for plain text, "w" is only used on a file that was just created or is empty.
     */
    private fun openForWrite(uri: Uri, fresh: Boolean): OutputStream {
        var lastError: Exception? = null
        for (mode in listOf("wt", "rwt")) {
            try {
                contentResolver.openOutputStream(uri, mode)?.let { return it }
            } catch (e: SecurityException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (fresh || isVault || querySize(uri) == 0L) {
            try {
                contentResolver.openOutputStream(uri, "w")?.let { return it }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw ReplaceNotSupportedException(
            "This storage doesn't allow changing an existing file." +
                (lastError?.message?.let { "\n\nDetails: $it" } ?: "")
        )
    }

    private fun hasWriteAccess(uri: Uri): Boolean =
        checkUriPermission(
            uri, android.os.Process.myPid(), android.os.Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED

    private fun queryName(uri: Uri): String? {
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
        } catch (e: Exception) {
            null
        }
        return name ?: uri.lastPathSegment
    }

    private fun querySize(uri: Uri): Long? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
        } catch (e: Exception) {
            null
        }
    }

    // ---------- Encryption flows ----------

    /** Encrypts the current text into a new .sev file. [originalUri] is offered for deletion afterwards. */
    private fun startEncryptFlow(originalUri: Uri?) {
        promptNewPassword("Set a password") { pw ->
            val salt = VaultCrypto.newSalt()
            runInBackground("Preparing encryption…", work = {
                try {
                    VaultCrypto.deriveKey(pw, salt, VaultCrypto.ITERATIONS)
                } finally {
                    pw.fill('\u0000')
                }
            }, done = { key ->
                val originalName = fileName
                wipeKey()
                setVault(key, salt, VaultCrypto.ITERATIONS)
                pendingEncrypt = PendingEncrypt(originalUri, originalName)
                if (!fileName.endsWith(".sev")) fileName = "$fileName.sev"
                updateTitle()
                saveAs()
            }, failed = { e -> toast("Encryption failed: ${e.message}") })
        }
    }

    private fun changePassword() {
        val salt = vaultSalt ?: return
        val iterations = vaultIterations
        promptPassword("Current password") { cur ->
            runInBackground("Checking…", work = {
                try {
                    VaultCrypto.deriveKey(cur, salt, iterations)
                } finally {
                    cur.fill('\u0000')
                }
            }, done = { k ->
                val ok = MessageDigest.isEqual(k, vaultKey ?: ByteArray(0))
                k.fill(0)
                if (!ok) {
                    toast("Wrong password")
                } else {
                    askNewPasswordAndReencrypt()
                }
            }, failed = { e -> toast("Error: ${e.message}") })
        }
    }

    private fun askNewPasswordAndReencrypt() {
        promptNewPassword("New password") { pw ->
            val newSalt = VaultCrypto.newSalt()
            runInBackground("Re-encrypting…", work = {
                try {
                    VaultCrypto.deriveKey(pw, newSalt, VaultCrypto.ITERATIONS)
                } finally {
                    pw.fill('\u0000')
                }
            }, done = { newKey ->
                val uri = currentUri
                if (!isVault || uri == null) {
                    newKey.fill(0)
                } else {
                    val oldKey = vaultKey
                    val oldSalt = vaultSalt
                    val oldIter = vaultIterations
                    vaultKey = newKey
                    vaultSalt = newSalt
                    vaultIterations = VaultCrypto.ITERATIONS
                    val revert = {
                        newKey.fill(0)
                        vaultKey = oldKey
                        vaultSalt = oldSalt
                        vaultIterations = oldIter
                        toast("Password not changed")
                    }
                    try {
                        writeVerified(uri, fresh = false)
                        oldKey?.fill(0)
                        draftDelete(uri)
                        dirty = false
                        updateTitle()
                        toast("Password changed")
                    } catch (e: Exception) {
                        if (needsReplace(e)) {
                            offerReplace(uri, onSuccess = {
                                oldKey?.fill(0)
                                toast("Password changed")
                            }, onCancel = revert)
                        } else {
                            revert()
                            showSaveError(e)
                        }
                    }
                }
            }, failed = { e -> toast("Error: ${e.message}") })
        }
    }

    private fun offerDeleteOriginal(uri: Uri, name: String) {
        secure(
            AlertDialog.Builder(this)
                .setTitle("Delete the unencrypted original?")
                .setMessage("\"$name\" still exists on your phone without encryption. Delete it now?")
                .setPositiveButton("Delete") { _, _ ->
                    val ok = try {
                        DocumentsContract.deleteDocument(contentResolver, uri)
                    } catch (e: Exception) {
                        false
                    }
                    if (ok) {
                        toast("Original deleted")
                    } else {
                        secure(
                            AlertDialog.Builder(this)
                                .setMessage("Couldn't delete it from here. Please delete \"$name\" with your file manager, and empty its trash/bin if it has one.")
                                .setPositiveButton("OK", null)
                                .show()
                        )
                    }
                }
                .setNegativeButton("Keep", null)
                .show()
        )
    }

    // ---------- Encrypted drafts (unsaved changes) ----------
    // Stored in the app's private storage, encrypted exactly like the file itself
    // (same password), so they are as safe as the file. Never plain text.

    private fun draftFile(uri: Uri): File {
        val dir = File(filesDir, "drafts").apply { mkdirs() }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(uri.toString().toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, hash)
    }

    private fun draftSave(uri: Uri): Boolean {
        val key = vaultKey ?: return false
        val salt = vaultSalt ?: return false
        val plain = editor.text.toString().toByteArray(Charsets.UTF_8)
        return try {
            val enc = VaultCrypto.encrypt(plain, key, salt, vaultIterations)
            val f = draftFile(uri)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(enc)
            tmp.renameTo(f)
        } catch (e: Exception) {
            false
        } finally {
            plain.fill(0)
        }
    }

    private fun draftDelete(uri: Uri) {
        try { draftFile(uri).delete() } catch (_: Exception) { }
    }

    private fun offerDraftRestore(uri: Uri) {
        val key = vaultKey ?: return
        val f = draftFile(uri)
        if (!f.exists()) return
        val plain = try {
            VaultCrypto.decrypt(f.readBytes(), key)
        } catch (e: Exception) {
            return   // made with a different password; leave it alone
        }
        val draftText = String(plain, Charsets.UTF_8)
        plain.fill(0)
        if (draftText == editor.text.toString()) {
            f.delete(); return
        }
        val whenSaved = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(f.lastModified()))
        secure(
            AlertDialog.Builder(this)
                .setTitle("Unsaved changes found")
                .setMessage("You have changes to this file from $whenSaved that weren't saved. Restore them?")
                .setPositiveButton("Restore") { _, _ ->
                    setEditorText(draftText)
                    dirty = true
                    updateTitle()
                    toast("Restored. Tap Save to keep them.")
                }
                .setNegativeButton("Discard") { _, _ -> f.delete() }
                .setCancelable(false)
                .show()
        )
    }

    // ---------- Lock / unlock ----------

    private fun setVault(key: ByteArray, salt: ByteArray, iterations: Int) {
        vaultKey = key
        vaultSalt = salt
        vaultIterations = iterations
        editor.isSaveEnabled = false     // decrypted text must never go into saved state
        resetIdleTimer()
    }

    private fun wipeKey() {
        vaultKey?.fill(0)
        vaultKey = null
        vaultSalt = null
        handler.removeCallbacks(idleLock)
        editor.isSaveEnabled = true
    }

    private fun lock() {
        if (!isVault) return
        val uri = currentUri
        if (dirty && uri != null) {
            // Keep an encrypted copy of the changes first, then try to save normally.
            val kept = draftSave(uri)
            val saved = canWrite && try {
                writeVerified(uri, fresh = false); true
            } catch (e: Exception) {
                false
            }
            if (saved) draftDelete(uri)
            else if (kept) toast("Changes kept (encrypted). You'll be asked to restore them on unlock.")
            else toast("Couldn't save your last changes before locking")
        }
        lockedUri = uri
        wipeKey()
        hideSearch()
        searchInput.setText("")
        setEditorText("")
        currentUri = null
        dirty = false
        if (lockedUri != null) showLockedUi() else {
            fileName = DEFAULT_NAME
            showUnlockedUi()
        }
        updateTitle()
    }

    private fun unlock() {
        val uri = lockedUri ?: return
        loadFile(uri)
    }

    private fun showLockedUi() {
        editor.isEnabled = false
        editor.hint = "Locked. Tap ⋮ → Unlock."
    }

    private fun showUnlockedUi() {
        editor.isEnabled = true
        editor.hint = null
    }

    private fun resetIdleTimer() {
        handler.removeCallbacks(idleLock)
        if (isVault) handler.postDelayed(idleLock, IDLE_LOCK_MS)
    }

    // ---------- Clipboard protection ----------

    private fun onClipChanged() {
        if (!isVault || !hasWindowFocus()) return
        // Android 13+: mark the copied text as sensitive so its preview is hidden.
        if (Build.VERSION.SDK_INT >= 33 &&
            SystemClock.elapsedRealtime() - lastSensitiveSet > 1000
        ) {
            val clip = clipboard.primaryClip
            if (clip != null &&
                clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) != true
            ) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                lastSensitiveSet = SystemClock.elapsedRealtime()
                clipboard.setPrimaryClip(clip)
            }
        }
        handler.removeCallbacks(clearClipboard)
        handler.postDelayed(clearClipboard, CLIPBOARD_CLEAR_MS)
    }

    private fun wipeClipboard() {
        try {
            if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
            else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        } catch (_: Exception) { }
    }

    /** In encrypted files, the selection menu offers only cut/copy/paste/select all. */
    private val selectionFilter = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            filterSelectionMenu(menu); return true
        }
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            filterSelectionMenu(menu); return true
        }
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
        override fun onDestroyActionMode(mode: ActionMode) {}
    }

    private fun filterSelectionMenu(menu: Menu) {
        if (!isVault) return
        val allowed = setOf(
            android.R.id.cut, android.R.id.copy, android.R.id.paste,
            android.R.id.pasteAsPlainText, android.R.id.selectAll
        )
        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            if (item.itemId !in allowed) item.isVisible = false
        }
    }

    // ---------- Dialog helpers ----------

    private fun promptPassword(title: String, onOk: (CharArray) -> Unit) {
        val input = passwordField("Password")
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(padded(input))
            .setPositiveButton("OK", null)
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { unlockPromptShowing = false }
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.isEmpty()) return@setOnClickListener
                val pw = input.takeChars()
                dlg.dismiss()
                onOk(pw)
            }
        }
        unlockPromptShowing = true
        secure(dlg)
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    private fun promptNewPassword(title: String, onOk: (CharArray) -> Unit) {
        val pw1 = passwordField("Password")
        val pw2 = passwordField("Repeat password")
        val note = TextView(this).apply {
            text = "At least $MIN_PASSWORD characters. A long passphrase is best.\n" +
                "If you forget it, the file CANNOT be recovered."
            textSize = 13f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(pw1); addView(pw2); addView(note)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(padded(box))
            .setPositiveButton("OK", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (pw1.text.length < MIN_PASSWORD) {
                    pw1.error = "Use at least $MIN_PASSWORD characters"
                    return@setOnClickListener
                }
                val a = pw1.takeChars()
                val b = pw2.takeChars()
                val same = a.contentEquals(b)
                b.fill('\u0000')
                if (!same) {
                    a.fill('\u0000')
                    pw2.error = "Passwords don't match. Enter both again."
                    pw1.requestFocus()
                    return@setOnClickListener
                }
                dlg.dismiss()
                onOk(a)
            }
        }
        secure(dlg)
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        pw1.requestFocus()
    }

    private fun passwordField(hintText: String) = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        hint = hintText
        isSaveEnabled = false
    }

    private fun padded(v: View): View {
        val pad = (20 * resources.displayMetrics.density).toInt()
        return FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(v)
        }
    }

    private fun secure(dlg: AlertDialog) {
        dlg.window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
    }

    /** Runs slow work (key derivation) off the main thread with a "please wait" dialog. */
    private fun <T> runInBackground(
        message: String,
        work: () -> T,
        done: (T) -> Unit,
        failed: (Throwable) -> Unit
    ) {
        val dlg = AlertDialog.Builder(this).setMessage(message).setCancelable(false).create()
        secure(dlg)
        dlg.show()
        Thread {
            val result = runCatching(work)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                dlg.dismiss()
                result.onSuccess(done).onFailure(failed)
            }
        }.start()
    }

    private fun EditText.takeChars(): CharArray {
        val e = text
        val out = CharArray(e.length)
        e.getChars(0, e.length, out, 0)
        e.clear()
        return out
    }

    private fun setEditorText(text: String) {
        loading = true
        try {
            editor.setText(text)
        } finally {
            loading = false
        }
    }

    private fun updateTitle() {
        val mark = if (dirty) "• " else ""
        actionBar?.title = when {
            isLocked -> "🔒 Locked: $fileName"
            isVault -> "🔒 $mark$fileName" + if (canWrite) "" else " (read-only)"
            else -> "$mark$fileName" + if (canWrite) "" else " (read-only)"
        }
        invalidateOptionsMenu()
    }

    // ---------- Search ----------

    private fun showSearch() {
        if (isLocked) return
        searchBar.visibility = View.VISIBLE
        searchInput.requestFocus()
        searchInput.selectAll()
        getSystemService(InputMethodManager::class.java)
            ?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
        if (searchInput.text.isNotEmpty()) {
            runSearch()
            goToNearest()
        }
    }

    private fun hideSearch() {
        searchBar.visibility = View.GONE
        resetSearch()
        editor.requestFocus()
    }

    private fun resetSearch() {
        clearHighlights()
        matches = emptyList()
        matchIndex = -1
        searchStale = true
        matchInfo.text = ""
    }

    private fun runSearch() {
        clearHighlights()
        matches = emptyList()
        matchIndex = -1
        searchStale = false

        val query = searchInput.text.toString()
        queryLength = query.length
        if (query.isEmpty()) {
            matchInfo.text = ""
            return
        }

        val text = editor.text.toString()
        val ignoreCase = !matchCase.isChecked
        val found = ArrayList<Int>()
        var i = text.indexOf(query, 0, ignoreCase)
        while (i >= 0) {
            found.add(i)
            i = text.indexOf(query, i + query.length, ignoreCase)
        }
        matches = found

        val spannable: Spannable = editor.text
        for (start in found.take(MAX_HIGHLIGHTS)) {
            val span = BackgroundColorSpan(highlightColor)
            spannable.setSpan(span, start, start + queryLength, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            highlightSpans.add(span)
        }
        updateMatchInfo()
    }

    private fun goToNearest() {
        if (matches.isEmpty()) {
            updateMatchInfo(); return
        }
        val cursor = editor.selectionStart.coerceAtLeast(0)
        val idx = matches.indexOfFirst { it >= cursor }
        selectMatch(if (idx >= 0) idx else 0)
    }

    private fun findNext() {
        if (searchStale) {
            runSearch()
            if (matches.isEmpty()) return
            val cursor = editor.selectionEnd.coerceAtLeast(0)
            val idx = matches.indexOfFirst { it >= cursor }
            selectMatch(if (idx >= 0) idx else 0)
            return
        }
        if (matches.isEmpty()) return
        selectMatch((matchIndex + 1) % matches.size)
    }

    private fun findPrev() {
        if (searchStale) {
            runSearch()
            if (matches.isEmpty()) return
            val cursor = editor.selectionStart.coerceAtLeast(0)
            val idx = matches.indexOfLast { it < cursor }
            selectMatch(if (idx >= 0) idx else matches.size - 1)
            return
        }
        if (matches.isEmpty()) return
        selectMatch(if (matchIndex <= 0) matches.size - 1 else matchIndex - 1)
    }

    private fun selectMatch(index: Int) {
        matchIndex = index
        val start = matches[index]
        val end = start + queryLength
        val text = editor.text

        currentSpan?.let { text.removeSpan(it) }
        val span = BackgroundColorSpan(currentColor)
        text.setSpan(span, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        currentSpan = span

        editor.setSelection(start, end)
        editor.post { editor.bringPointIntoView(start) }
        updateMatchInfo()
    }

    private fun updateMatchInfo() {
        matchInfo.text = when {
            searchInput.text.isEmpty() -> ""
            matches.isEmpty() -> "0/0"
            else -> "${matchIndex + 1}/${matches.size}"
        }
    }

    private fun clearHighlights() {
        val text = editor.text
        highlightSpans.forEach { text.removeSpan(it) }
        highlightSpans.clear()
        currentSpan?.let { text.removeSpan(it) }
        currentSpan = null
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private abstract class SimpleWatcher : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
    }

    companion object {
        private const val REQ_OPEN = 1
        private const val REQ_SAVE_AS = 2
        private const val REQ_REPLACE = 3
        private const val MAX_BYTES = 2L * 1024 * 1024
        private const val MAX_HIGHLIGHTS = 1000
        private const val MIN_PASSWORD = 10
        private const val IDLE_LOCK_MS = 3 * 60 * 1000L
        private const val CLIPBOARD_CLEAR_MS = 30 * 1000L
        private const val DEFAULT_NAME = "Untitled.txt"
        private const val KEY_URI = "uri"
        private const val KEY_NAME = "name"
        private const val KEY_DIRTY = "dirty"
        private const val KEY_LOCKED_URI = "locked_uri"
    }
}
