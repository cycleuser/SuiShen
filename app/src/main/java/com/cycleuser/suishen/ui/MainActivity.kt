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
        (fragments[R.id.nav_chat] as? ChatFragment)?.prefill(
            getString(R.string.library_ask_template, label),
        )
    }

    /**
     * The fragment instance for a tab, created on first use and kept.
     *
     * After a recreation (a night-mode flip, a process death) the FragmentManager
     * already holds its own restored copies. Adopting those, instead of building a
     * second set that never reaches the screen, is what keeps a hand-off - a
     * question from the shelf, a shared picture - from being handed to a fragment
     * nobody added, where it would be silently dropped.
     */
    private fun ensure(itemId: Int): Fragment {
        fragments[itemId]?.let { return it }
        supportFragmentManager.findFragmentByTag("tab-$itemId")?.let { restored ->
            fragments[itemId] = restored
            return restored
        }
        return fragments.getOrPut(itemId) {
            when (itemId) {
                R.id.nav_models -> ModelsFragment()
                R.id.nav_library -> LibraryFragment()
                R.id.nav_caps -> CapsFragment()
                R.id.nav_settings -> SettingsFragment()
                else -> ChatFragment()
            }
        }
    }

    /**
     * Show one tab by hiding the others, never by replace().
     *
     * replace() removes the outgoing fragment, and a removed fragment runs
     * onDestroy - while this activity keeps the instance and adds it back later.
     * That combination silently killed whatever a tab was holding. The listening
     * and picture-reading scope was cancelled on the very first tab switch, so
     * after one visit to another tab the mic recorded into nothing and the
     * picture button did nothing at all; a download that finished while you were
     * reading called back into a dead view; a long copy stayed half-finished; the
     * half-typed message was gone. Hiding keeps the view alive, so all of that
     * keeps working, and a tab shows what it showed when you left it.
     *
     * The price is that a hidden tab is not paused, so every tab refreshes again
     * in onHiddenChanged - which it needed anyway to catch what changed while it
     * was out of sight.
     */
    private fun show(itemId: Int): Boolean {
        val fragment = ensure(itemId)

        if (binding.bottomNav.selectedItemId != itemId) {
            navigating = true
            binding.bottomNav.selectedItemId = itemId
            navigating = false
        }
        val transaction = supportFragmentManager.beginTransaction().setReorderingAllowed(true)
        fragments.values.forEach { other ->
            if (other !== fragment && other.isAdded) transaction.hide(other)
        }
        if (fragment.isAdded) transaction.show(fragment)
        else transaction.add(R.id.container, fragment, "tab-$itemId")
        transaction.commit()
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
