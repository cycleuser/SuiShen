package com.cycleuser.suishen.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.cycleuser.suishen.R
import com.cycleuser.suishen.agent.AgentRuntime
import com.cycleuser.suishen.databinding.ActivityMainBinding
import com.cycleuser.suishen.service.AgentService
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.Prefs

/**
 * The one screen. Four tabs share a single activity so that the model, its KV
 * cache and the transcript survive every tab switch without any plumbing.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val fragments = HashMap<Int, Fragment>()

    /** Guards against the bottom-nav listener re-entering [show]. */
    private var navigating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.cycleuser.suishen.util.Insets.apply(binding.root)

        binding.bottomNav.setOnItemSelectedListener { item ->
            if (navigating) {
                true
            } else {
                show(item.itemId)
            }
        }

        if (savedInstanceState == null) {
            show(R.id.nav_chat)
        } else {
            show(binding.bottomNav.selectedItemId.takeIf { it != 0 } ?: R.id.nav_chat)
        }

        val prefs = Prefs(this)
        if (prefs.keepServiceRunning) AgentService.start(this)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** The bubble and `adb shell am start` both drive the app through extras. */
    private fun handleIntent(intent: Intent?) {
        val i = intent ?: return
        if (i.getBooleanExtra(EXTRA_SELFTEST, false)) {
            // Flag first, then navigate: the fragment runs the suite once its view
            // exists, so this works even when the screen is locked.
            (ensure(R.id.nav_caps) as? CapsFragment)?.let { it.autoSelfTest = true }
            show(R.id.nav_caps)
            i.removeExtra(EXTRA_SELFTEST)
        }
        if (i.getBooleanExtra(EXTRA_SURVEY, false)) {
            (ensure(R.id.nav_caps) as? CapsFragment)?.let { it.autoSurvey = true }
            show(R.id.nav_caps)
            i.removeExtra(EXTRA_SURVEY)
        }
        val ask = i.getStringExtra(EXTRA_ASK)
        if (!ask.isNullOrBlank()) {
            show(R.id.nav_chat)
            (fragments[R.id.nav_chat] as? ChatFragment)?.submit(ask)
            i.removeExtra(EXTRA_ASK)
        }
        val prefill = i.getStringExtra(EXTRA_PREFILL)
        if (!prefill.isNullOrBlank()) {
            show(R.id.nav_chat)
            (fragments[R.id.nav_chat] as? ChatFragment)?.prefill(prefill)
            i.removeExtra(EXTRA_PREFILL)
        }
        // Share a picture from any app and let the phone read it.
        if (i.action == Intent.ACTION_SEND) {
            AppLog.i("share", "SEND intent, stream=${i.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)}")
            val uri = @Suppress("DEPRECATION")
            i.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
            if (uri != null) {
                show(R.id.nav_chat)
                (fragments[R.id.nav_chat] as? ChatFragment)?.readSharedImage(uri)
                i.removeExtra(Intent.EXTRA_STREAM)
                i.action = null
            }
        }
    }

    /** Switch tabs from a fragment without duplicating the nav wiring. */
    fun openTab(itemId: Int) {
        show(itemId)
    }

    /**
     * Puts a question about a work into the chat box, without sending it.
     *
     * The shelf knows the book; the user decides what to ask about it.
     */
    fun askFromLibrary(label: String) {
        show(R.id.nav_chat)
        (fragments[R.id.nav_chat] as? ChatFragment)?.prefill("讲讲 $label 的主要内容")
    }

    /** The fragment instance for a tab, created on first use and kept. */
    private fun ensure(itemId: Int): Fragment = fragments.getOrPut(itemId) {
        when (itemId) {
            R.id.nav_models -> ModelsFragment()
            R.id.nav_library -> LibraryFragment()
            R.id.nav_caps -> CapsFragment()
            R.id.nav_settings -> SettingsFragment()
            else -> ChatFragment()
        }
    }

    private fun show(itemId: Int): Boolean {
        val tag = "tab-$itemId"
        val fragment = ensure(itemId)
        val alreadyAdded = fragment.isAdded

        if (binding.bottomNav.selectedItemId != itemId) {
            navigating = true
            binding.bottomNav.selectedItemId = itemId
            navigating = false
        }
        if (!alreadyAdded) {
            supportFragmentManager.beginTransaction()
                .setReorderingAllowed(true)
                .replace(R.id.container, fragment, tag)
                .commit()
        }
        return true
    }

    companion object {
        const val EXTRA_ASK = "ask"
        const val EXTRA_PREFILL = "prefill"
        const val EXTRA_SELFTEST = "selftest"
        const val EXTRA_SURVEY = "survey"
    }
}

/** Shared by the fragments to reach the singleton runtime. */
internal fun Fragment.runtime() = AgentRuntime
