package io.github.anyims.ui

import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import com.google.android.material.snackbar.Snackbar
import io.github.anyims.R
import io.github.anyims.databinding.ActivityMainBinding
import io.github.anyims.engine.VoWiFiSessionManager
import io.github.anyims.ui.model.ClickDebouncer

/**
 * L0 Host Activity with Material 3 Toolbar, Edge-to-Edge WindowInsets handling,
 * 3-tab BottomNavigationView (Home, Diagnostics, Settings) preserved across configuration changes,
 * and centralized runtime permission handling with permanent-denial fallback to App Settings.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedTabId: Int = R.id.nav_home
    private val debouncer = ClickDebouncer(600L)

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        PermissionPromptPrefs.markRequested(this, results.keys)
        refreshActiveTabsAfterPermissionChange()

        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) {
            Snackbar.make(binding.coordinatorRoot, "权限已授予", Snackbar.LENGTH_SHORT).show()
            return@registerForActivityResult
        }

        val anyPermanentlyDenied = denied.any { perm ->
            !shouldShowRequestPermissionRationale(perm)
        }
        if (anyPermanentlyDenied) {
            Snackbar.make(
                binding.coordinatorRoot,
                R.string.sheet_perm_denied_permanently,
                Snackbar.LENGTH_LONG
            ).setAction(R.string.action_open_app_settings) {
                if (!openAppDetailsSettings(this)) {
                    Toast.makeText(
                        this,
                        "请到系统设置中手动开启权限",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.show()
        } else {
            Snackbar.make(
                binding.coordinatorRoot,
                "未授权，部分功能将受限",
                Snackbar.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VoWiFiSessionManager.ensureInitialized(applicationContext)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        setupToolbar()

        selectedTabId = savedInstanceState?.getInt(KEY_SELECTED_TAB, R.id.nav_home) ?: R.id.nav_home
        setupBottomNavigation()
        selectTab(selectedTabId)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SELECTED_TAB, selectedTabId)
    }

    fun requestRuntimePermissions(permissions: Array<String>) {
        if (permissions.isEmpty()) return
        PermissionPromptPrefs.markRequested(this, permissions.toList())
        requestPermissionsLauncher.launch(permissions)
    }

    fun refreshToolbarSubtitle() {
        if (!::binding.isInitialized) return
        binding.toolbarMain.subtitle = null
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val initialAppBarTop = binding.appBarLayout.paddingTop
        val initialBottomNavBottom = binding.bottomNavigation.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.coordinatorRoot) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())

            binding.appBarLayout.updatePadding(
                top = initialAppBarTop + sysBars.top,
                left = sysBars.left,
                right = sysBars.right
            )

            binding.bottomNavigation.isVisible = !imeVisible
            binding.bottomNavigation.updatePadding(
                left = sysBars.left,
                right = sysBars.right,
                bottom = initialBottomNavBottom + sysBars.bottom
            )

            binding.fragmentContainer.updatePadding(
                left = sysBars.left,
                right = sysBars.right,
                bottom = if (imeVisible) imeInsets.bottom else 0
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.coordinatorRoot)
    }

    private fun setupToolbar() {
        binding.toolbarMain.inflateMenu(R.menu.menu_home_toolbar)
        binding.toolbarMain.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_sim_profiles -> {
                    if (debouncer.tryAcquire("toolbar_open_sim_profiles")) {
                        startActivity(SimProfilesActivity.createIntent(this))
                    }
                    true
                }
                R.id.action_refresh_status -> {
                    val home = supportFragmentManager.findFragmentByTag(TAG_HOME) as? HomeFragment
                    home?.triggerManualRefresh()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupBottomNavigation() {
        // Sync selected item before attaching listener to avoid duplicate initial selection callback
        if (binding.bottomNavigation.selectedItemId != selectedTabId) {
            binding.bottomNavigation.selectedItemId = selectedTabId
        }
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            selectTab(item.itemId)
            true
        }
        binding.bottomNavigation.setOnItemReselectedListener { item ->
            val tag = tagForTab(item.itemId)
            val active = supportFragmentManager.findFragmentByTag(tag)
            (active as? ScrollableTab)?.scrollToTop()
        }
    }

    private fun selectTab(tabId: Int) {
        val normalizedId = when (tabId) {
            R.id.nav_home, R.id.nav_diagnostics, R.id.nav_settings -> tabId
            else -> R.id.nav_home
        }
        selectedTabId = normalizedId

        val targetTag = tagForTab(normalizedId)
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()

        val existingTags = listOf(TAG_HOME, TAG_DIAGNOSTICS, TAG_SETTINGS)
        var targetFragment = fm.findFragmentByTag(targetTag)

        for (tag in existingTags) {
            val frag = fm.findFragmentByTag(tag) ?: continue
            if (tag != targetTag) {
                tx.hide(frag)
                tx.setMaxLifecycle(frag, Lifecycle.State.STARTED)
            }
        }

        if (targetFragment == null) {
            targetFragment = createTabFragment(normalizedId)
            tx.add(R.id.fragment_container, targetFragment, targetTag)
        } else {
            tx.show(targetFragment)
        }
        tx.setMaxLifecycle(targetFragment, Lifecycle.State.RESUMED)
        tx.commitNowAllowingStateLoss()

        updateToolbarForTab(normalizedId)
    }

    private fun updateToolbarForTab(tabId: Int) {
        val profilesItem = binding.toolbarMain.menu.findItem(R.id.action_sim_profiles)
        val refreshItem = binding.toolbarMain.menu.findItem(R.id.action_refresh_status)
        when (tabId) {
            R.id.nav_home -> {
                binding.toolbarMain.setTitle(R.string.home_title)
                profilesItem?.isVisible = true
                refreshItem?.isVisible = true
                refreshToolbarSubtitle()
            }
            R.id.nav_diagnostics -> {
                binding.toolbarMain.setTitle(R.string.diag_title)
                binding.toolbarMain.subtitle = null
                profilesItem?.isVisible = false
                refreshItem?.isVisible = false
            }
            R.id.nav_settings -> {
                binding.toolbarMain.setTitle(R.string.settings_title)
                binding.toolbarMain.subtitle = null
                profilesItem?.isVisible = false
                refreshItem?.isVisible = false
            }
        }
    }

    private fun refreshActiveTabsAfterPermissionChange() {
        (supportFragmentManager.findFragmentByTag(TAG_HOME) as? HomeFragment)?.refreshAll()
        (supportFragmentManager.findFragmentByTag(TAG_SETTINGS) as? SettingsFragment)?.refreshAll()
    }

    private fun tagForTab(tabId: Int): String = when (tabId) {
        R.id.nav_diagnostics -> TAG_DIAGNOSTICS
        R.id.nav_settings -> TAG_SETTINGS
        else -> TAG_HOME
    }

    private fun createTabFragment(tabId: Int): Fragment = when (tabId) {
        R.id.nav_diagnostics -> DiagnosticsFragment()
        R.id.nav_settings -> SettingsFragment()
        else -> HomeFragment()
    }

    companion object {
        private const val KEY_SELECTED_TAB = "main_selected_tab_id"
        private const val TAG_HOME = "tab_home"
        private const val TAG_DIAGNOSTICS = "tab_diagnostics"
        private const val TAG_SETTINGS = "tab_settings"
    }
}
