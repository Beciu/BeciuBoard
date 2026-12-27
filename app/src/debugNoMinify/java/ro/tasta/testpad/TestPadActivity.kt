// SPDX-License-Identifier: GPL-3.0-only
package ro.tasta.testpad

import android.app.Activity
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ContentInfoCompat
import androidx.core.view.ViewCompat

/** Debug-only text box that accepts images like a chat app and logs what arrives. */
class TestPadActivity : Activity() {
    private var clearReceiver: android.content.BroadcastReceiver? = null

    override fun onDestroy() {
        clearReceiver?.let { unregisterReceiver(it) }
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val acceptImages = intent.getBooleanExtra("images", true)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 340, 32, 32) }
        val status = TextView(this).apply { text = if (acceptImages) "accepts images" else "text only" }
        val image = ImageView(this)
        val edit = EditText(this).apply { hint = "type here"; minLines = 2 }
        if (intent.getBooleanExtra("bench", false)) {
            // typing benchmark: multi-line, sentence caps, autocorrect, and no learning so runs repeat exactly
            edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            edit.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            edit.maxLines = 6
            // external tap bench (any keyboard): every change of the text goes to logcat, a broadcast clears the box
            edit.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    Log.i("TASTA_PAD", "text=" + s.toString().replace("\n", "\\n"))
                    // some apps restart input after every change of the text
                    if (intent.getBooleanExtra("restart", false))
                        edit.post { getSystemService(android.view.inputmethod.InputMethodManager::class.java).restartInput(edit) }
                }
            })
            clearReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context?, i: android.content.Intent?) {
                    edit.setText("")
                    Log.i("TASTA_PAD", "cleared")
                }
            }
            val filter = android.content.IntentFilter("ro.tasta.testpad.CLEAR")
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(clearReceiver, filter, RECEIVER_EXPORTED)
            else registerReceiver(clearReceiver, filter)
            if (intent.getBooleanExtra("plain", false)) {
                // a field that asks for nothing: one line, no autocorrect flag (like most search boxes)
                edit.inputType = InputType.TYPE_CLASS_TEXT
                edit.maxLines = 1
            }
        }
        if (acceptImages) {
            ViewCompat.setOnReceiveContentListener(edit, arrayOf("image/*")) { _, payload ->
                val split = payload.partition { it.uri != null }
                val uris = split.first
                if (uris != null) {
                    val clip = uris.clip
                    for (i in 0 until clip.itemCount) {
                        val uri = clip.getItemAt(i).uri
                        val mime = clip.description.getMimeType(0)
                        val size = contentResolver.openInputStream(uri)?.use { it.readBytes().size } ?: -1
                        Log.i("TASTA_TESTPAD", "received $uri mime=$mime bytes=$size source=${uris.source}")
                        status.text = "received $mime, $size bytes"
                        if (Build.VERSION.SDK_INT >= 28) {
                            val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(contentResolver, uri))
                            image.setImageDrawable(d)
                            (d as? AnimatedImageDrawable)?.start()
                        }
                    }
                }
                split.second
            }
        }
        root.addView(status)
        root.addView(edit)
        root.addView(image, LinearLayout.LayoutParams(600, 600))
        setContentView(root)
        edit.requestFocus()
    }
}
