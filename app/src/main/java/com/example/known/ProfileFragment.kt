package com.example.known

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import java.util.Locale

class ProfileFragment : Fragment() {

    private lateinit var tvUsername: TextView
    private lateinit var tvRankTitle: TextView
    private lateinit var tvXpFraction: TextView
    private lateinit var progressXp: LinearProgressIndicator

    private lateinit var tvStatKnownPct: TextView
    private lateinit var tvStatHexes: TextView
    private lateinit var tvStatMiles: TextView
    private lateinit var tvStatHvz: TextView

    private lateinit var switchPublicStats: MaterialSwitch
    private lateinit var switchBackgroundTracking: MaterialSwitch
    private lateinit var toggleUnits: MaterialButtonToggleGroup

    private lateinit var logoutBtn: MaterialButton

    private var totalMilesLogged = 0.0
    private var useMiles = true

    // Android 13+ requires notification permission to show the persistent tracking banner,
    // so start the service right after the prompt
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        startBackgroundTrackingService()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_profile, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        bindViews(view)
        loadSavedSettings()
        loadUserProfile()
        setupListeners()
        setupBackgroundTrackingToggle(switchBackgroundTracking)
    }

    private fun bindViews(view: View) {
        tvUsername = view.findViewById(R.id.tv_username)
        tvRankTitle = view.findViewById(R.id.tv_rank_title)
        tvXpFraction = view.findViewById(R.id.tv_xp_fraction)
        progressXp = view.findViewById(R.id.progress_xp)

        tvStatKnownPct = view.findViewById(R.id.tv_stat_known_pct)
        tvStatHexes = view.findViewById(R.id.tv_stat_hexes)
        tvStatMiles = view.findViewById(R.id.tv_stat_miles)
        tvStatHvz = view.findViewById(R.id.tv_stat_hvz)

        switchPublicStats = view.findViewById(R.id.switch_public_stats)
        switchBackgroundTracking = view.findViewById(R.id.switch_background_tracking)
        toggleUnits = view.findViewById(R.id.toggle_units)
        logoutBtn = view.findViewById(R.id.logout_btn)
    }

    // load all the user's saved settings
    private fun loadSavedSettings() {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        switchPublicStats.isChecked = prefs.getBoolean("share_public_stats", true)
        switchBackgroundTracking.isChecked = prefs.getBoolean("bg_tracking_enabled", false)
        useMiles = prefs.getBoolean("use_miles", true)

        toggleUnits.check(if (useMiles) R.id.btn_unit_miles else R.id.btn_unit_km)
        refreshDistanceDisplay()
    }

    // load their information to the profile
    private fun loadUserProfile() {
        tvUsername.text = FirebaseRepository.getCurrentUser()?.displayName ?: "Explorer"

        viewLifecycleOwner.lifecycleScope.launch {
            val profile = FirebaseRepository.getCurrentUserProfile()
            if (profile != null) {
                tvUsername.text = profile.username
                switchPublicStats.isChecked = profile.isPublicStats
                updateStats(
                    xp = profile.totalXp.toInt(),
                    cellsUnlocked = profile.zonesUnlocked.toInt(),
                    miles = profile.milesLogged,
                    bonusZones = profile.bonusZonesClaimed.toInt()
                )
            }
        }
    }

    private fun setupListeners() {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)

        // Sync the public stats toggle to both local prefs and Firestore
        // so the leaderboard respects it
        switchPublicStats.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("share_public_stats", isChecked).apply()
            FirebaseRepository.updatePublicStatsPreference(isChecked)
        }

        // miles / km
        toggleUnits.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                useMiles = (checkedId == R.id.btn_unit_miles)
                prefs.edit().putBoolean("use_miles", useMiles).apply()
                refreshDistanceDisplay()
            }
        }

        // Shut down background tracking,
        // sign out of Firebase + Credential Manager,
        // and go back to login screen
        logoutBtn.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Logout?")
                .setMessage("Are you sure you want to log out?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Yes") { _, _ ->
                    // Stop background tracking service if running on logout
                    prefs.edit().putBoolean("bg_tracking_enabled", false).apply()
                    requireContext().stopService(Intent(requireContext(), LocationTrackingService::class.java))

                    FirebaseRepository.signOut()
                    updateStats(xp = 0, cellsUnlocked = 0, miles = 0.0, bonusZones = 0)

                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val credentialManager = CredentialManager.create(requireContext())
                            credentialManager.clearCredentialState(ClearCredentialStateRequest())
                        } catch (_: Exception) {
                        }

                        val intent = Intent(requireContext(), LoginActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                        }
                        startActivity(intent)
                        requireActivity().finish()
                    }
                }
                .show()
        }
    }

    // Start or stop the FOREGROUND location service
    // when the user flips the BACKGROUND tracking switch
    private fun setupBackgroundTrackingToggle(switchBgTracking: MaterialSwitch) {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        switchBgTracking.isChecked = prefs.getBoolean("bg_tracking_enabled", false)

        switchBgTracking.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("bg_tracking_enabled", isChecked).apply()

            if (isChecked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        requireContext(),
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    startBackgroundTrackingService()
                }
            } else {
                val stopIntent = Intent(requireContext(), LocationTrackingService::class.java)
                requireContext().stopService(stopIntent)
            }
        }
    }

    private fun startBackgroundTrackingService() {
        val startIntent = Intent(requireContext(), LocationTrackingService::class.java)
        ContextCompat.startForegroundService(requireContext(), startIntent)
    }

    private fun refreshDistanceDisplay() {
        tvStatMiles.text = if (useMiles) {
            String.format(Locale.US, "%.1f mi", totalMilesLogged)
        } else {
            String.format(Locale.US, "%.1f km", totalMilesLogged * 1.60934)
        }
    }

    // Calculate current level (every 1,000 XP) and refresh the 4 stat tiles on the profile card
    fun updateStats(xp: Int, cellsUnlocked: Int, miles: Double, bonusZones: Int) {
        val level = (xp / 1000) + 1
        val currentLevelXp = xp % 1000
        val knownPct = (cellsUnlocked / 500.0) * 100.0

        tvRankTitle.text = "Level $level"
        tvXpFraction.text = "$currentLevelXp / 1,000 XP"
        progressXp.progress = currentLevelXp

        tvStatKnownPct.text = String.format(Locale.US, "%.1f%%", knownPct)
        tvStatHexes.text = cellsUnlocked.toString()
        tvStatHvz.text = bonusZones.toString()

        totalMilesLogged = miles
        refreshDistanceDisplay()
    }
}