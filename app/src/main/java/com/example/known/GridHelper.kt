package com.example.known

import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import kotlin.math.floor



object GridHelper {
    // Each grid square is 0.0015 degrees wide/tall (roughly a 150m x 150m city block)
    const val CELL_SIZE = 0.0015

    // Convert any GPS coordinate into its matching grid square ID (like "27180_-49320")
    fun getCellId(lat: Double, lng: Double): String {
        val latIdx = floor(lat / CELL_SIZE).toLong()
        val lngIdx = floor(lng / CELL_SIZE).toLong()
        return "${latIdx}_${lngIdx}"
    }
    data class VisitReward(
        val xpEarned: Int,
        val isNewDiscovery: Boolean,
        val isSpecialBonus: Boolean
    )

    // Turn a cell ID back into its 4 corner coordinates so Google Maps can draw the square polygon
    fun getCellCorners(cellId: String): List<LatLng> {
        val parts = cellId.split("_")
        val latIdx = parts[0].toLong()
        val lngIdx = parts[1].toLong()

        val south = latIdx * CELL_SIZE
        val north = south + CELL_SIZE
        val west = lngIdx * CELL_SIZE
        val east = west + CELL_SIZE

        return listOf(
            LatLng(south, west), // Bottom-Left
            LatLng(north, west), // Top-Left
            LatLng(north, east), // Top-Right
            LatLng(south, east)  // Bottom-Right
        )
    }

    // For navigating to a square by getting its coordinates.
    fun getCellCenter(cellId: String): LatLng {
        val corners = getCellCorners(cellId)
        val avgLat = corners.map { it.latitude }.average()
        val avgLng = corners.map { it.longitude }.average()
        return LatLng(avgLat, avgLng)
    }
}