package com.cycleuser.assistant.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.cycleuser.assistant.R
import com.cycleuser.assistant.agent.AgentRuntime
import com.cycleuser.assistant.databinding.ActivityMainBinding
import com.cycleuser.assistant.service.AgentService
import com.cycleuser.assistant.util.AppLog
import com.cycleuser.assistant.util.Prefs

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
        val ask = i.getStringExtra(EXTRA_ASK)
        if (!ask.isNullOrBlank()) {
            show(R.id.nav_chat)
            (fragments[R.id.nav_chat] as? ChatFragment)?.submit(ask)
            i.removeExtra(EXTRA_ASK)
        }
    }

    /** The fragment instance for a tab, created on first use and kept. */
    private fun ensure(itemId: Int): Fragment = fragments.getOrPut(itemId) {
        when (itemId) {
            R.id.nav_models -> ModelsFragment()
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
        const val EXTRA_SELFTEST = "selftest"
    }
}

/** Shared by the fragments to reach the singleton runtime. */
internal fun Fragment.runtime() = AgentRuntime
