package io.github.ahmadrun.perch

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/** Appears in Android's share menu as "Perch". Links open on the laptop, text is copied there, files are offered. */
class ShareActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val i = intent
        @Suppress("DEPRECATION")
        val files = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty().filterNotNull()
            else -> emptyList()
        }
        val text = i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val said = when {
            !Link.connected -> { if (Link.laptop != null) LinkService.start(this); R.string.not_connected }
            files.isNotEmpty() -> { LinkService.send(this, files); null }
            Link.webLink(text) != null -> { Link.sendLink(text); R.string.link_sent }
            text.isNotEmpty() -> if (Link.sendClip(text)) R.string.clip_sent else R.string.clip_big
            else -> R.string.nothing
        }
        if (said != null) Toast.makeText(this, said, Toast.LENGTH_SHORT).show()
        finish()
    }
}

/** Invisible for a moment: Android lets only the app in front read the clipboard. */
class ClipActivity : Activity() {
    private var done = false
    override fun onWindowFocusChanged(focus: Boolean) {
        if (!focus || done) return
        done = true
        Toast.makeText(this, Link.sendClipboard(this), Toast.LENGTH_SHORT).show()
        finish()
    }
}
