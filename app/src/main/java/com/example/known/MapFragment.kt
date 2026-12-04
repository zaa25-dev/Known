package com.example.known

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.OnMapReadyCallback
import com.google.android.gms.maps.SupportMapFragment
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MapColorScheme
import com.google.android.gms.maps.model.Polygon
import com.google.android.gms.maps.model.PolygonOptions
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

data class CellData(
    val cellId: String,
    var visitCount: Int,
    var lastMode: String,
    val firstVisitedTimestamp: Long = System.currentTimeMillis(),
    var lastVisitedTimestamp: Long = System.currentTimeMillis()
)

data class BonusCell(
    val cellId: String,
    val expiresAt: Long = System.currentTimeMillis() + (45 * 60 * 1000L)
)

class MapFragment : Fragment(), OnMapReadyCallback {

    private lateinit var googleMap: GoogleMap
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private var isFirstLocationFix = true

    private val renderedPolygons = mutableMapOf<String, Polygon>()
    private val visitedCells = mutableMapOf<String, CellData>()
    private var lastCellId: String? = null

    private val activeBonusCells = mutableMapOf<String, BonusCell>()
    private val renderedBonusPolygons = mutableMapOf<String, Polygon>()

    // Global contested sectors (only active when Turf Mode is switched on)
    private val globalSectors = mutableMapOf<String, SectorTurf>()
    private val renderedRivalPolygons = mutableMapOf<String, Polygon>()

    // Keep track of the active bottom sheet and countdown job so sheets never stack or leak
    // had issue where the sheet would duplicate
    private var activeBottomSheet: BottomSheetDialog? = null
    private var bonusCountdownJob: Job? = null

    private var lastKnownLatLng: LatLng? = null

    private fun isTurfModeEnabled(): Boolean {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("turf_mode_enabled", false)
    }

    // Ask for location access when the map loads so we can actually track where the user walks
    private val locationPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        when {
            permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true -> {
                enableLiveLocation()
            }
            else -> {
                Toast.makeText(
                    requireContext(),
                    "Location permission is required to map your route.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_map, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        fusedLocationClient = LocationServices.getFusedLocationProviderClient(requireActivity())
        setupLocationCallback()

        val mapFragment = childFragmentManager.findFragmentById(R.id.map_fragment) as? SupportMapFragment
        mapFragment?.getMapAsync(this)

        val fabRecenter = view.findViewById<com.google.android.material.floatingactionbutton.FloatingActionButton>(R.id.fab_recenter)
        fabRecenter.setOnClickListener {
            val target = lastKnownLatLng
            if (target != null && ::googleMap.isInitialized) {
                googleMap.animateCamera(CameraUpdateFactory.newLatLngZoom(target, 16.5f))
            } else if (ContextCompat.checkSelfPermission(
                    requireContext(),
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                @SuppressLint("MissingPermission")
                fusedLocationClient.lastLocation.addOnSuccessListener { loc ->
                    if (loc != null && ::googleMap.isInitialized) {
                        val latLng = LatLng(loc.latitude, loc.longitude)
                        lastKnownLatLng = latLng
                        googleMap.animateCamera(CameraUpdateFactory.newLatLngZoom(latLng, 16.5f))
                    }
                }
            }
        }
    }

    override fun onMapReady(map: GoogleMap) {
        googleMap = map
        googleMap.mapColorScheme = MapColorScheme.FOLLOW_SYSTEM // forgot to change this, oops, was hard set to dark before

        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        val hasSavedLocation = prefs.contains("last_known_lat") && prefs.contains("last_known_lng")
        val savedLat = prefs.getFloat("last_known_lat", 0f).toDouble()
        val savedLng = prefs.getFloat("last_known_lng", 0f).toDouble()

        if (hasSavedLocation) {
            val savedZoom = prefs.getFloat("last_known_zoom", 16f)
            googleMap.moveCamera(
                CameraUpdateFactory.newLatLngZoom(LatLng(savedLat, savedLng), savedZoom)
            )
        }

        // Pull existing visited squares (and global turf if opted in) before starting GPS
        viewLifecycleOwner.lifecycleScope.launch {
            val saved = FirebaseRepository.loadVisitedCells()
            if (saved.isNotEmpty()) {
                visitedCells.putAll(saved)
            }

            // Restore persisted bonus zones immediately if we have saved coordinates
            if (hasSavedLocation) {
                ensureBonusSquaresAround(savedLat, savedLng)
            }

            if (isTurfModeEnabled()) {
                val loadedSectors = FirebaseRepository.loadAllSectors()
                val seededSectors = FirebaseRepository.seedSectorsFromVisitedCells(
                    visited = visitedCells,
                    existingSectors = loadedSectors
                )
                globalSectors.clear()
                globalSectors.putAll(seededSectors)
            }
            renderVisibleGrid()
            checkAndRequestPermissions()
            checkPendingFocusCell()
        }

        // Redraw whichever squares are inside the camera view whenever the user pans or zooms
        googleMap.setOnCameraIdleListener {
            renderVisibleGrid()
        }

        // Handle taps on bonus zones, rival turf squares, or regular explored squares
        googleMap.setOnPolygonClickListener { polygon ->
            val tag = polygon.tag as? String ?: return@setOnPolygonClickListener

            // Gold bonus square tapped — show the live countdown and Navigate button
            if (tag.startsWith("BONUS:")) {
                val cellId = tag.removePrefix("BONUS:")
                if (cellId in activeBonusCells) {
                    showBonusBottomSheet(cellId)
                }
                return@setOnPolygonClickListener
            }

            // Rival-owned turf square tapped — open the Turf mini-leaderboard sheet
            // different from the normal one
            if (tag.startsWith("RIVAL:")) {
                val cellId = tag.removePrefix("RIVAL:")
                showTurfSectorBottomSheet(cellId)
                return@setOnPolygonClickListener
            }

            // Regular visited square tapped — show the Turf mini-leaderboard if Turf Mode is ON,
            // otherwise show personal tier & visit stats
            if (isTurfModeEnabled()) {
                showTurfSectorBottomSheet(tag)
            } else {
                val data = visitedCells[tag] ?: return@setOnPolygonClickListener
                showCellDetailsBottomSheet(data)
            }
        }
    }

    // Standard bottom sheet for personal exploration mode (Turf Mode OFF)
    private fun showCellDetailsBottomSheet(data: CellData) {
        activeBottomSheet?.dismiss()
        val dialog = BottomSheetDialog(requireContext())
        activeBottomSheet = dialog

        val sheetView = layoutInflater.inflate(R.layout.bottom_sheet_details, null)

        val tvTitle = sheetView.findViewById<TextView>(R.id.tv_sheet_title)
        val tvSubtitle = sheetView.findViewById<TextView>(R.id.tv_sheet_subtitle)
        val tvRow1Label = sheetView.findViewById<TextView>(R.id.tv_row1_label)
        val tvRow1Value = sheetView.findViewById<TextView>(R.id.tv_row1_value)
        val tvRow2Label = sheetView.findViewById<TextView>(R.id.tv_row2_label)
        val tvRow2Value = sheetView.findViewById<TextView>(R.id.tv_row2_value)

        val dateStr = SimpleDateFormat("MMM d, yyyy 'at' h:mm a", Locale.US)
            .format(Date(data.firstVisitedTimestamp))

        val tierLabel = when {
            data.visitCount == 1 -> "Newly Discovered (Tier 1)"
            data.visitCount in 2..3 -> "Familiar Route (Tier 2)"
            data.visitCount in 4..6 -> "Frequent Territory (Tier 3)"
            else -> "Mastered Zone (Tier 4)"
        }

        tvTitle.text = "Territory Details"
        tvSubtitle.text = tierLabel
        tvRow1Label.text = "Total Visits"
        tvRow1Value.text = "${data.visitCount}"
        tvRow2Label.text = "First Explored"
        tvRow2Value.text = dateStr

        dialog.setContentView(sheetView)
        dialog.show()
    }

    // Turf Mode bottom sheet: shows current owner, defense level, and a ranked leaderboard
    // of every player's touch count on this tile
    private fun showTurfSectorBottomSheet(cellId: String) {
        activeBottomSheet?.dismiss()
        val dialog = BottomSheetDialog(requireContext())
        activeBottomSheet = dialog

        val sheetView = layoutInflater.inflate(R.layout.bottom_sheet_details, null)

        val tvTitle = sheetView.findViewById<TextView>(R.id.tv_sheet_title)
        val tvSubtitle = sheetView.findViewById<TextView>(R.id.tv_sheet_subtitle)
        val tvRow1Label = sheetView.findViewById<TextView>(R.id.tv_row1_label)
        val tvRow1Value = sheetView.findViewById<TextView>(R.id.tv_row1_value)
        val tvRow2Label = sheetView.findViewById<TextView>(R.id.tv_row2_label)
        val tvRow2Value = sheetView.findViewById<TextView>(R.id.tv_row2_value)
        val layoutLeaderboard = sheetView.findViewById<LinearLayout>(R.id.layout_tile_leaderboard)
        val containerRanks = sheetView.findViewById<LinearLayout>(R.id.container_tile_ranks)
        val btnNavigate = sheetView.findViewById<MaterialButton>(R.id.btn_sheet_navigate)

        val myUid = FirebaseRepository.getCurrentUser()?.uid

        fun bindSectorSheet(sector: SectorTurf?) {
            layoutLeaderboard.visibility = View.VISIBLE
            containerRanks.removeAllViews()

            // Brief loading state while Firestore finishes syncing a newly seeded or just-tapped tile
            if (sector == null) {
                tvTitle.text = "Territory Details"
                tvSubtitle.text = "Syncing turf stats..."
                tvRow1Label.text = "Defense Level"
                tvRow1Value.text = "—"
                tvRow2Label.text = "Total Tile Touches"
                tvRow2Value.text = "—"
                btnNavigate.visibility = View.GONE
                return
            }

            val isMine = sector.ownerUid == myUid
            val totalTouches = sector.touches.values.sum().coerceAtLeast(1)

            tvTitle.text = if (isMine) "Your Territory" else "Rival Turf • ${sector.ownerName}"
            tvSubtitle.text = if (isMine) {
                "Each visit stacks +1 defense & climbs this tile's board"
            } else {
                "Walk here ${sector.defense}x to break defense & capture (+150 XP)"
            }

            tvRow1Label.text = "Defense Level"
            tvRow1Value.text = "${sector.defense}"

            tvRow2Label.text = "Total Tile Touches"
            tvRow2Value.text = "$totalTouches"

            // Build ranked rows sorted by most touches on this specific square
            val rankedEntries = sector.touches.entries.sortedByDescending { it.value }
            if (rankedEntries.isEmpty()) {
                addLeaderboardRow(
                    container = containerRanks,
                    rankText = "#1",
                    playerText = if (isMine) "${sector.ownerName} (You)" else sector.ownerName,
                    countText = "1 touch",
                    isMe = isMine
                )
            } else {
                rankedEntries.forEachIndexed { index, (uid, count) ->
                    val entryIsMe = (uid == myUid)
                    val baseName = sector.touchNames[uid] ?: "Explorer"
                    val displayName = if (entryIsMe) "$baseName (You)" else baseName
                    val touchLabel = if (count == 1) "1 touch" else "$count touches"

                    addLeaderboardRow(
                        container = containerRanks,
                        rankText = "#${index + 1}",
                        playerText = displayName,
                        countText = touchLabel,
                        isMe = entryIsMe
                    )
                }
            }

            // Show navigation button when tapping a rival's square so you can go capture it
            if (!isMine) {
                btnNavigate.text = "Navigate to Rival Turf"
                btnNavigate.visibility = View.VISIBLE
                btnNavigate.setOnClickListener {
                    dialog.dismiss()
                    openGoogleMapsNavigation(cellId)
                }
            } else {
                btnNavigate.visibility = View.GONE
            }
        }

        bindSectorSheet(globalSectors[cellId])
        dialog.setContentView(sheetView)
        dialog.show()

        // Pull live touch counts from Firestore so the leaderboard updates immediately
        viewLifecycleOwner.lifecycleScope.launch {
            val fresh = FirebaseRepository.getSectorDetails(cellId)
            if (fresh != null && dialog.isShowing) {
                globalSectors[cellId] = fresh
                bindSectorSheet(fresh)
            }
        }
    }

    // Helper to add a clean ranked row (#1 Name — X touches) inside the bottom sheet leaderboard
    private fun addLeaderboardRow(
        container: LinearLayout,
        rankText: String,
        playerText: String,
        countText: String,
        isMe: Boolean
    ) {
        val context = requireContext()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dpToPx(6), 0, dpToPx(6))
        }

        val primaryColor = MaterialColors.getColor(
            container,
            android.R.attr.colorPrimary,
            0xFFBB86FC.toInt()
        )
        val onSurfaceColor = MaterialColors.getColor(
            container,
            com.google.android.material.R.attr.colorOnSurface,
            0xFFFFFFFF.toInt()
        )

        val tvRank = TextView(context).apply {
            text = rankText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(primaryColor)
            layoutParams = LinearLayout.LayoutParams(dpToPx(32), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val tvName = TextView(context).apply {
            text = playerText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            if (isMe) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(if (isMe) primaryColor else onSurfaceColor)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val tvTouches = TextView(context).apply {
            text = countText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(if (isMe) primaryColor else onSurfaceColor)
        }

        row.addView(tvRank)
        row.addView(tvName)
        row.addView(tvTouches)
        container.addView(row)
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()

    // Gold Bonus Zone bottom sheet with a live ticking MM:SS countdown
    private fun showBonusBottomSheet(cellId: String) {
        activeBottomSheet?.dismiss()
        bonusCountdownJob?.cancel()

        val dialog = BottomSheetDialog(requireContext())
        activeBottomSheet = dialog

        val sheetView = layoutInflater.inflate(R.layout.bottom_sheet_details, null)

        val tvTitle = sheetView.findViewById<TextView>(R.id.tv_sheet_title)
        val tvSubtitle = sheetView.findViewById<TextView>(R.id.tv_sheet_subtitle)
        val tvRow1Label = sheetView.findViewById<TextView>(R.id.tv_row1_label)
        val tvRow1Value = sheetView.findViewById<TextView>(R.id.tv_row1_value)
        val tvRow2Label = sheetView.findViewById<TextView>(R.id.tv_row2_label)
        val tvRow2Value = sheetView.findViewById<TextView>(R.id.tv_row2_value)
        val btnNavigate = sheetView.findViewById<MaterialButton>(R.id.btn_sheet_navigate)

        tvTitle.text = "2.5x High-Value Bonus Zone"
        tvSubtitle.text = "Travel into this square before the timer hits zero"
        tvRow1Label.text = "Bonus Reward"
        tvRow1Value.text = "+250 XP"
        tvRow2Label.text = "Time Remaining"

        btnNavigate.text = "Navigate to Bonus Zone"
        btnNavigate.visibility = View.VISIBLE
        btnNavigate.setOnClickListener {
            dialog.dismiss()
            openGoogleMapsNavigation(cellId)
        }

        dialog.setOnDismissListener {
            bonusCountdownJob?.cancel()
        }

        dialog.setContentView(sheetView)
        dialog.show()

        // Tick every second while the sheet is open; if it expires, rotate to 3 new bonus squares
        bonusCountdownJob = viewLifecycleOwner.lifecycleScope.launch {
            while (dialog.isShowing) {
                val bonus = activeBonusCells[cellId]
                val remainingMs = (bonus?.expiresAt ?: 0L) - System.currentTimeMillis()

                if (remainingMs <= 0L) {
                    tvRow2Value.text = "Expired — refreshing..."
                    delay(800L)
                    dialog.dismiss()
                    val target = googleMap.cameraPosition.target
                    ensureBonusSquaresAround(target.latitude, target.longitude)
                    renderVisibleGrid()
                    break
                }

                val totalSeconds = remainingMs / 1000L
                val mins = totalSeconds / 60L
                val secs = totalSeconds % 60L
                tvRow2Value.text = String.format(Locale.US, "%02d:%02d", mins, secs)

                delay(1000L)
            }
        }
    }

    // Only draw squares that are actually visible on screen right now
    private fun renderVisibleGrid() {
        if (!::googleMap.isInitialized) return

        val bounds = googleMap.projection.visibleRegion.latLngBounds
        val turfEnabled = isTurfModeEnabled()
        val myUid = FirebaseRepository.getCurrentUser()?.uid

        // Any square currently owned by another player renders as crimson rival turf
        val rivalOwnedIds = if (turfEnabled) {
            globalSectors.filterValues { it.ownerUid.isNotEmpty() && it.ownerUid != myUid }.keys
        } else {
            emptySet()
        }

        val iterator = renderedPolygons.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val corners = GridHelper.getCellCorners(entry.key)
            val isOnScreen = corners.any { bounds.contains(it) }
            if (!isOnScreen || entry.key !in visitedCells || entry.key in rivalOwnedIds) {
                entry.value.remove()
                iterator.remove()
            }
        }

        for ((cellId, cellData) in visitedCells) {
            if (cellId in rivalOwnedIds) continue

            val corners = GridHelper.getCellCorners(cellId)
            val isOnScreen = corners.any { bounds.contains(it) }
            if (!isOnScreen) continue

            val existingPolygon = renderedPolygons[cellId]
            if (existingPolygon != null) {
                applyCoverageStyle(existingPolygon, cellData.visitCount)
            } else {
                val polygon = googleMap.addPolygon(
                    PolygonOptions()
                        .addAll(corners)
                        .strokeWidth(0f)
                        .clickable(true)
                )
                polygon.tag = cellId
                applyCoverageStyle(polygon, cellData.visitCount)
                renderedPolygons[cellId] = polygon
            }
        }

        renderRivalGrid(bounds, turfEnabled, rivalOwnedIds)
        renderBonusGrid(bounds)
    }

    // Draw rival-controlled squares in translucent crimson when Turf Mode is active
    private fun renderRivalGrid(
        bounds: LatLngBounds,
        turfEnabled: Boolean,
        rivalOwnedIds: Set<String>
    ) {
        val iterator = renderedRivalPolygons.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val corners = GridHelper.getCellCorners(entry.key)
            val isOnScreen = corners.any { bounds.contains(it) }
            if (!turfEnabled || !isOnScreen || entry.key !in rivalOwnedIds) {
                entry.value.remove()
                iterator.remove()
            }
        }

        if (!turfEnabled) return

        for (cellId in rivalOwnedIds) {
            val corners = GridHelper.getCellCorners(cellId)
            val isOnScreen = corners.any { bounds.contains(it) }
            if (!isOnScreen || cellId in renderedRivalPolygons) continue

            val polygon = googleMap.addPolygon(
                PolygonOptions()
                    .addAll(corners)
                    .fillColor(0x55EF5350.toInt())    // Translucent Crimson fill
                    .strokeColor(0xFFE53935.toInt())  // Red border
                    .strokeWidth(3f)
                    .clickable(true)
            )
            polygon.tag = "RIVAL:$cellId"
            renderedRivalPolygons[cellId] = polygon
        }
    }

    // Draw the active gold bonus zones
    private fun renderBonusGrid(bounds: LatLngBounds) {
        val iterator = renderedBonusPolygons.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val corners = GridHelper.getCellCorners(entry.key)
            val isOnScreen = corners.any { bounds.contains(it) }
            if (!isOnScreen || entry.key !in activeBonusCells) {
                entry.value.remove()
                iterator.remove()
            }
        }

        for (cellId in activeBonusCells.keys) {
            val corners = GridHelper.getCellCorners(cellId)
            val isOnScreen = corners.any { bounds.contains(it) }
            if (!isOnScreen || cellId in renderedBonusPolygons) continue

            val polygon = googleMap.addPolygon(
                PolygonOptions()
                    .addAll(corners)
                    .fillColor(0x66FFD54F.toInt())    // Translucent Gold fill
                    .strokeColor(0xFFFFB300.toInt())  // Amber-Gold border
                    .strokeWidth(4f)
                    .clickable(true)
            )
            polygon.tag = "BONUS:$cellId"
            renderedBonusPolygons[cellId] = polygon
        }
    }

    private fun ensureBonusSquaresAround(lat: Double, lng: Double) {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val batchDurationMs = 45 * 60 * 1000L // 45-minute window per batch

        val savedExpiresAt = prefs.getLong("bonus_batch_expires_at", 0L)
        val savedCellIds = prefs.getStringSet("bonus_batch_cells", emptySet()) ?: emptySet()

        // Fix for the issue of squares constantly changing with each map opening.
        // now they stay and only change when claimed or expired
        if (savedExpiresAt > now && savedCellIds.isNotEmpty()) {
            activeBonusCells.clear()
            for (id in savedCellIds) {
                if (id !in visitedCells) {
                    activeBonusCells[id] = BonusCell(cellId = id, expiresAt = savedExpiresAt)
                }
            }
            if (activeBonusCells.isNotEmpty()) {
                return
            }
        }

        // Timer expired (or player claimed all 3)
        // spawn 3 fresh bonus squares and reset the clock
        activeBonusCells.clear()
        val newExpiresAt = now + batchDurationMs
        var attempts = 0

        while (activeBonusCells.size < 3 && attempts < 30) {
            attempts++

            val distanceMeters = 200.0 + (Math.random() * 400.0)
            val bearingRad = Math.random() * 2.0 * Math.PI

            val dLat = (distanceMeters * cos(bearingRad)) / 111_320.0
            val dLng = (distanceMeters * sin(bearingRad)) / (111_320.0 * cos(Math.toRadians(lat)))

            val candidateCellId = GridHelper.getCellId(lat + dLat, lng + dLng)

            if (candidateCellId !in visitedCells && candidateCellId !in activeBonusCells) {
                activeBonusCells[candidateCellId] = BonusCell(
                    cellId = candidateCellId,
                    expiresAt = newExpiresAt
                )
            }
        }

        prefs.edit()
            .putLong("bonus_batch_expires_at", newExpiresAt)
            .putStringSet("bonus_batch_cells", activeBonusCells.keys.toSet())
            .apply()
    }

    private fun applyCoverageStyle(polygon: Polygon, visits: Int) {
        polygon.fillColor = when {
            visits == 1 -> 0x55B0BEC5.toInt()     // Soft Silver (1 visit)
            visits in 2..3 -> 0x66CE93D8.toInt()  // Light Purple (2-3 visits)
            visits in 4..6 -> 0x77AB47BC.toInt()  // Medium Purple (4-6 visits)
            else -> 0x886A1B9A.toInt()            // Deep Purple (7+ visits)
        }
    }

    private fun checkAndRequestPermissions() {
        val hasFine = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (hasFine) {
            enableLiveLocation()
        } else {
            val permissionsToRequest = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                permissionsToRequest.add(Manifest.permission.ACTIVITY_RECOGNITION)
            }
            locationPermissionRequest.launch(permissionsToRequest.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableLiveLocation() {
        if (!::googleMap.isInitialized) return

        googleMap.isMyLocationEnabled = true
        googleMap.uiSettings.isMyLocationButtonEnabled = false

        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 3000L)
            .setMinUpdateDistanceMeters(5f)
            .build()

        fusedLocationClient.requestLocationUpdates(
            locationRequest,
            locationCallback,
            Looper.getMainLooper()
        )
    }

    // Watch GPS updates and unlock a new square whenever the player crosses into a different grid cell
    private fun setupLocationCallback() {
        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                val currentLatLng = LatLng(location.latitude, location.longitude)
                lastKnownLatLng = currentLatLng
                val currentCellId = GridHelper.getCellId(location.latitude, location.longitude)

                ensureBonusSquaresAround(location.latitude, location.longitude)

                val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
                val savedLastCellId = prefs.getString("last_recorded_cell_id", null)

                if (isFirstLocationFix) {
                    googleMap.animateCamera(CameraUpdateFactory.newLatLngZoom(currentLatLng, 16f))
                    isFirstLocationFix = false
                    lastCellId = currentCellId

                    if (currentCellId !in visitedCells && currentCellId != savedLastCellId) {
                        recordCellEntry(currentCellId)
                    } else {
                        prefs.edit().putString("last_recorded_cell_id", currentCellId).apply()
                        renderVisibleGrid()
                    }
                    return
                }

                if (currentCellId != lastCellId && currentCellId != savedLastCellId) {
                    lastCellId = currentCellId
                    recordCellEntry(currentCellId)
                }
            }
        }
    }

    // Save the newly entered square, calculate XP, check if it claimed a gold bonus or contested turf,
    // and update today's Daily Bounty
    private fun recordCellEntry(cellId: String) {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("last_recorded_cell_id", cellId).apply()

        val now = System.currentTimeMillis()
        val existing = visitedCells[cellId]
        val isNewDiscovery = (existing == null)
        val claimedBonus = activeBonusCells.remove(cellId) != null

        if (existing != null) {
            existing.visitCount += 1
            existing.lastVisitedTimestamp = now
        } else {
            visitedCells[cellId] = CellData(
                cellId = cellId,
                visitCount = 1,
                lastMode = "EXPLORE",
                firstVisitedTimestamp = now,
                lastVisitedTimestamp = now
            )
        }

        val xpEarned = when {
            claimedBonus -> 250
            isNewDiscovery -> 100
            else -> 25
        }

        if (claimedBonus) {
            prefs.edit()
                .putStringSet("bonus_batch_cells", activeBonusCells.keys.toSet())
                .apply()
            Toast.makeText(requireContext(), "Bonus Zone Claimed! +250 XP", Toast.LENGTH_SHORT).show()
        }

        val reward = GridHelper.VisitReward(
            xpEarned = xpEarned,
            isNewDiscovery = isNewDiscovery,
            isSpecialBonus = claimedBonus
        )

        FirebaseRepository.recordCellVisit(
            cellId = cellId,
            mode = "EXPLORE",
            reward = reward
        )

        // If Turf Mode is toggled ON, also claim/fortify/raid this sector globally
        if (isTurfModeEnabled()) {
            viewLifecycleOwner.lifecycleScope.launch {
                val (turfResult, updatedSector) = FirebaseRepository.recordTurfTouch(cellId)
                if (updatedSector != null) {
                    globalSectors[cellId] = updatedSector
                    renderVisibleGrid()
                }

                if (turfResult.bonusXp > 0) {
                    FirebaseRepository.awardBonusXp(turfResult.bonusXp)
                }

                val isRivalAction = turfResult.action == "RAIDED" || turfResult.action == "CAPTURED"
                when (turfResult.action) {
                    "FORTIFIED" -> Toast.makeText(
                        requireContext(),
                        "Turf Fortified! Defense: ${turfResult.newDefense} (+${turfResult.bonusXp} XP)",
                        Toast.LENGTH_SHORT
                    ).show()
                    "RAIDED" -> Toast.makeText(
                        requireContext(),
                        "Raided ${turfResult.rivalName}'s Turf! Defense left: ${turfResult.newDefense} (+${turfResult.bonusXp} XP)",
                        Toast.LENGTH_SHORT
                    ).show()
                    "CAPTURED" -> Toast.makeText(
                        requireContext(),
                        "Turf Captured from ${turfResult.rivalName}! +${turfResult.bonusXp} XP",
                        Toast.LENGTH_LONG
                    ).show()
                }

                updateDailyQuest(
                    isNewDiscovery = isNewDiscovery,
                    isSpecialBonus = claimedBonus,
                    isRivalTurf = isRivalAction
                )
            }
        } else {
            updateDailyQuest(
                isNewDiscovery = isNewDiscovery,
                isSpecialBonus = claimedBonus,
                isRivalTurf = false
            )
        }

        renderVisibleGrid()
    }

    private fun updateDailyQuest(
        isNewDiscovery: Boolean,
        isSpecialBonus: Boolean,
        isRivalTurf: Boolean
    ) {
        val questBonusXp = DailyQuestManager.recordProgress(
            context = requireContext(),
            isNewDiscovery = isNewDiscovery,
            isSpecialBonus = isSpecialBonus,
            isRivalTurf = isRivalTurf
        )
        if (questBonusXp > 0) {
            Toast.makeText(
                requireContext(),
                "Daily Bounty Complete! +$questBonusXp XP",
                Toast.LENGTH_LONG
            ).show()

            FirebaseRepository.awardBonusXp(questBonusXp)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::googleMap.isInitialized &&
            ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            enableLiveLocation()
            // Re-sync global sectors whenever returning from Feed in case Turf Mode was toggled
            viewLifecycleOwner.lifecycleScope.launch {
                if (isTurfModeEnabled()) {
                    val loadedSectors = FirebaseRepository.loadAllSectors()
                    val seededSectors = FirebaseRepository.seedSectorsFromVisitedCells(
                        visited = visitedCells,
                        existingSectors = loadedSectors
                    )
                    globalSectors.clear()
                    globalSectors.putAll(seededSectors)
                }
                renderVisibleGrid()
                checkPendingFocusCell()
            }
        }
    }

    // Jump the camera straight to a contested square when tapped from a Feed "Turf Lost" alert
    private fun checkPendingFocusCell() {
        if (!::googleMap.isInitialized) return
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        val targetCellId = prefs.getString("focus_cell_id", null) ?: return

        prefs.edit().remove("focus_cell_id").apply()
        isFirstLocationFix = false // Prevent the initial GPS fix from snapping away from the target

        val center = GridHelper.getCellCenter(targetCellId)
        googleMap.animateCamera(CameraUpdateFactory.newLatLngZoom(center, 17f))
        showTurfSectorBottomSheet(targetCellId)
    }

    // Launch turn-by-turn directions to the center of the selected square
    private fun openGoogleMapsNavigation(cellId: String) {
        val center = GridHelper.getCellCenter(cellId)
        val navUri = Uri.parse("google.navigation:q=${center.latitude},${center.longitude}")
        val mapIntent = Intent(Intent.ACTION_VIEW, navUri).apply {
            setPackage("com.google.android.apps.maps")
        }

        if (mapIntent.resolveActivity(requireContext().packageManager) != null) {
            startActivity(mapIntent)
        } else {
            val webUri = Uri.parse(
                "https://www.google.com/maps/dir/?api=1&destination=${center.latitude},${center.longitude}"
            )
            startActivity(Intent(Intent.ACTION_VIEW, webUri))
        }
    }

    // when you change away from the map, save the spot you were last in so it doesnt
    // go back to that default coordinate
    override fun onPause() {
        super.onPause()
        bonusCountdownJob?.cancel()
        if (::googleMap.isInitialized) {
            val target = googleMap.cameraPosition.target
            requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
                .edit()
                .putFloat("last_known_lat", target.latitude.toFloat())
                .putFloat("last_known_lng", target.longitude.toFloat())
                .putFloat("last_known_zoom", googleMap.cameraPosition.zoom)
                .apply()
        }
        if (::fusedLocationClient.isInitialized && ::locationCallback.isInitialized) {
            fusedLocationClient.removeLocationUpdates(locationCallback)
        }
    }
}