package com.example.known

import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.tasks.await

data class UserProfile(
    val uid: String = "",
    val username: String = "Explorer",
    val totalXp: Long = 0L,
    val zonesUnlocked: Long = 0L,
    val milesLogged: Double = 0.0,
    val bonusZonesClaimed: Long = 0L,
    val isPublicStats: Boolean = true
)

// Represents the shared global turf state for a single 150m x 150m grid square
data class SectorTurf(
    val cellId: String = "",
    val ownerUid: String = "",
    val ownerName: String = "Explorer",
    val defense: Int = 1,
    val touches: Map<String, Int> = emptyMap(),
    val touchNames: Map<String, String> = emptyMap(),
    val lastUpdated: Long = 0L
)

// Result returned after stepping into a sector while Turf Mode is active
data class TurfResult(
    val action: String, // "CLAIMED", "FORTIFIED", "RAIDED", "CAPTURED", or "COOLDOWN"
    val bonusXp: Int,
    val newDefense: Int,
    val rivalName: String = ""
)

// Alert shown on Feed when a rival breaks your defense and captures one of your territories
data class LostTileAlert(
    val cellId: String = "",
    val capturedByName: String = "Rival",
    val capturedAt: Long = 0L
)

object FirebaseRepository {

    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }
    private val db: FirebaseFirestore by lazy { FirebaseFirestore.getInstance() }

    // Short per-cell cooldown (15s for live demos; bump to 5 * 60_000L later) to prevent border pacing
    private const val TURF_COOLDOWN_MS = 15_000L

    // In-memory cache of visited cells so MapFragment never has to re-fetch across tab switches
    private var cachedCells: MutableMap<String, CellData>? = null

    fun getCurrentUser(): FirebaseUser? = auth.currentUser

    // Sign in with Google using the native Android one.
    suspend fun signInWithGoogle(context: Context): Result<FirebaseUser> {
        return try {
            val credentialManager = CredentialManager.create(context)
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(false)
                .setServerClientId(context.getString(R.string.default_web_client_id))
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val result = credentialManager.getCredential(request = request, context = context)
            val credential = result.credential

            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val idToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
                val firebaseCred = GoogleAuthProvider.getCredential(idToken, null)
                val user = auth.signInWithCredential(firebaseCred).await().user
                    ?: return Result.failure(Exception("Firebase user was null"))

                ensureUserDocumentExists(user)
                Result.success(user)
            } else {
                Result.failure(Exception("Unexpected credential type"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Get all their information ready from the database for them
    suspend fun getCurrentUserProfile(): UserProfile? {
        val user = auth.currentUser ?: return null
        return try {
            val doc = db.collection("users").document(user.uid).get().await()
            if (doc.exists()) {
                UserProfile(
                    uid = doc.id,
                    username = doc.getString("username") ?: user.displayName ?: "Explorer",
                    totalXp = doc.getLong("totalXp") ?: 0L,
                    zonesUnlocked = doc.getLong("zonesUnlocked") ?: 0L,
                    milesLogged = doc.getDouble("milesLogged") ?: 0.0,
                    bonusZonesClaimed = doc.getLong("bonusZonesClaimed") ?: 0L,
                    isPublicStats = doc.getBoolean("isPublicStats") ?: true
                )
            } else {
                UserProfile(uid = user.uid, username = user.displayName ?: "Explorer")
            }
        } catch (e: Exception) {
            UserProfile(uid = user.uid, username = user.displayName ?: "Explorer")
        }
    }

    fun updatePublicStatsPreference(isPublic: Boolean) {
        val uid = auth.currentUser?.uid ?: return
        db.collection("users").document(uid)
            .set(mapOf("isPublicStats" to isPublic), SetOptions.merge())
    }

    fun signOut() {
        cachedCells = null
        auth.signOut()
    }

    // If you're a new user, you're added.
    private suspend fun ensureUserDocumentExists(user: FirebaseUser) {
        val userRef = db.collection("users").document(user.uid)
        val snapshot = userRef.get().await()
        if (!snapshot.exists()) {
            val initialProfile = hashMapOf(
                "uid" to user.uid,
                "username" to (user.displayName ?: "Explorer"),
                "hasSetUsername" to false,
                "totalXp" to 0L,
                "zonesUnlocked" to 0L,
                "milesLogged" to 0.0,
                "bonusZonesClaimed" to 0L,
                "isPublicStats" to true
            )
            userRef.set(initialProfile).await()
        }
    }

    // 3. Save a visited cell & increment user XP/counters in Firestore
    fun recordCellVisit(
        cellId: String,
        mode: String,
        reward: GridHelper.VisitReward,
        distanceMiles: Double = 0.093
    ) {
        val uid = auth.currentUser?.uid ?: return
        val now = System.currentTimeMillis()

        // Keep in-memory cache synchronized immediately (including lastVisitedTimestamp)
        cachedCells?.let { cache ->
            val current = cache[cellId]
            if (current != null) {
                current.visitCount += 1
                current.lastMode = mode
                current.lastVisitedTimestamp = now
            } else {
                cache[cellId] = CellData(
                    cellId = cellId,
                    visitCount = 1,
                    lastMode = mode,
                    firstVisitedTimestamp = now,
                    lastVisitedTimestamp = now
                )
            }
        }

        val userRef = db.collection("users").document(uid)
        val cellRef = userRef.collection("visited_cells").document(cellId)

        val cellUpdate = hashMapOf<String, Any>(
            "cellId" to cellId,
            "visitCount" to FieldValue.increment(1),
            "lastMode" to mode,
            "lastVisitedTimestamp" to now
        )
        if (reward.isNewDiscovery) {
            cellUpdate["firstVisitedTimestamp"] = now
        }
        cellRef.set(cellUpdate, SetOptions.merge())

        if (reward.xpEarned > 0) {
            val userUpdates = mutableMapOf<String, Any>(
                "totalXp" to FieldValue.increment(reward.xpEarned.toLong()),
                "milesLogged" to FieldValue.increment(distanceMiles)
            )
            if (reward.isNewDiscovery) {
                userUpdates["zonesUnlocked"] = FieldValue.increment(1)
            }
            if (reward.isSpecialBonus) {
                userUpdates["bonusZonesClaimed"] = FieldValue.increment(1)
            }
            userRef.set(userUpdates, SetOptions.merge())
        }
    }

    // Award standalone bonus XP (such as Daily Bounty or Turf Capture rewards)
    fun awardBonusXp(xp: Int) {
        if (xp <= 0) return
        val uid = auth.currentUser?.uid ?: return
        db.collection("users").document(uid)
            .set(
                mapOf("totalXp" to FieldValue.increment(xp.toLong())),
                SetOptions.merge()
            )
    }

    // 4. Load all visited cells for the signed-in user
    suspend fun loadVisitedCells(forceRefresh: Boolean = false): Map<String, CellData> {
        if (!forceRefresh && cachedCells != null) {
            return cachedCells!!
        }
        val uid = auth.currentUser?.uid ?: return emptyMap()
        return try {
            val snapshot = db.collection("users").document(uid)
                .collection("visited_cells")
                .get()
                .await()

            val loaded = snapshot.documents.associate { doc ->
                val id = doc.id
                val visits = (doc.getLong("visitCount") ?: 1L).toInt()
                val mode = doc.getString("lastMode") ?: "WALK"
                val firstTs = doc.getLong("firstVisitedTimestamp") ?: System.currentTimeMillis()
                val lastTs = doc.getLong("lastVisitedTimestamp") ?: firstTs
                id to CellData(
                    cellId = id,
                    visitCount = visits,
                    lastMode = mode,
                    firstVisitedTimestamp = firstTs,
                    lastVisitedTimestamp = lastTs
                )
            }.toMutableMap()

            cachedCells = loaded
            loaded
        } catch (e: Exception) {
            cachedCells ?: emptyMap()
        }
    }

    // 5. Fetch top explorers for the Feed Leaderboard
    suspend fun getTopLeaderboard(limit: Long = 10): List<UserProfile> {
        return try {
            val snapshot = db.collection("users")
                .orderBy("totalXp", Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()

            snapshot.documents.mapNotNull { doc ->
                UserProfile(
                    uid = doc.id,
                    username = doc.getString("username") ?: "Explorer",
                    totalXp = doc.getLong("totalXp") ?: 0L,
                    zonesUnlocked = doc.getLong("zonesUnlocked") ?: 0L,
                    milesLogged = doc.getDouble("milesLogged") ?: 0.0,
                    bonusZonesClaimed = doc.getLong("bonusZonesClaimed") ?: 0L,
                    isPublicStats = doc.getBoolean("isPublicStats") ?: true
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // 6. Load all globally contested sectors for Turf Mode
    suspend fun loadAllSectors(): Map<String, SectorTurf> {
        return try {
            val snapshot = db.collection("sectors").get().await()
            snapshot.documents.associate { doc ->
                doc.id to parseSectorDoc(doc.id, doc.data ?: emptyMap())
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    // Fetch a single sector's mini-leaderboard when the user taps a square on the map
    suspend fun getSectorDetails(cellId: String): SectorTurf? {
        return try {
            val doc = db.collection("sectors").document(cellId).get().await()
            if (doc.exists()) parseSectorDoc(doc.id, doc.data ?: emptyMap()) else null
        } catch (e: Exception) {
            null
        }
    }

    // Fetch sectors that rivals have captured from the signed-in user
    suspend fun getLostTiles(limit: Long = 5): List<LostTileAlert> {
        val uid = auth.currentUser?.uid ?: return emptyList()
        return try {
            val snapshot = db.collection("users").document(uid)
                .collection("lost_tiles")
                .orderBy("capturedAt", Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()

            snapshot.documents.mapNotNull { doc ->
                LostTileAlert(
                    cellId = doc.id,
                    capturedByName = doc.getString("capturedByName") ?: "Rival",
                    capturedAt = doc.getLong("capturedAt") ?: 0L
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // With the turf mode game active, you can start claiming squares and territory
    suspend fun recordTurfTouch(cellId: String): Pair<TurfResult, SectorTurf?> {
        val user = auth.currentUser ?: return Pair(TurfResult("COOLDOWN", 0, 1), null)
        val myUid = user.uid
        val myName = getCurrentUserProfile()?.username ?: user.displayName ?: "Explorer"
        val sectorRef = db.collection("sectors").document(cellId)
        val now = System.currentTimeMillis()

        return try {
            val outcome = db.runTransaction { tx ->
                val snap = tx.get(sectorRef)

                if (!snap.exists()) {
                    // Nobody owns this square yet, claim it at Defense 1
                    val touches = mapOf(myUid to 1)
                    val touchNames = mapOf(myUid to myName)
                    val data = mapOf(
                        "cellId" to cellId,
                        "ownerUid" to myUid,
                        "ownerName" to myName,
                        "defense" to 1,
                        "touches" to touches,
                        "touchNames" to touchNames,
                        "lastUpdated" to now
                    )
                    tx.set(sectorRef, data)
                    val turf = SectorTurf(cellId, myUid, myName, 1, touches, touchNames, now)
                    return@runTransaction Pair(TurfResult("CLAIMED", 25, 1), turf)
                }

                val existing = parseSectorDoc(cellId, snap.data ?: emptyMap())

                // Cooldown to prevent "back and forth"
                if (now - existing.lastUpdated < TURF_COOLDOWN_MS) {
                    return@runTransaction Pair(
                        TurfResult("COOLDOWN", 0, existing.defense, existing.ownerName),
                        existing
                    )
                }

                // Increment this player's touch count on the tile's mini-leaderboard in the bottom sheet
                val updatedTouches = existing.touches.toMutableMap()
                updatedTouches[myUid] = (updatedTouches[myUid] ?: 0) + 1

                val updatedNames = existing.touchNames.toMutableMap()
                updatedNames[myUid] = myName

                if (existing.ownerUid == myUid) {
                    // Stepping on your own turf stacks +1 defense
                    val newDefense = existing.defense + 1
                    tx.update(
                        sectorRef,
                        mapOf(
                            "ownerName" to myName,
                            "defense" to newDefense,
                            "touches" to updatedTouches,
                            "touchNames" to updatedNames,
                            "lastUpdated" to now
                        )
                    )
                    val turf = existing.copy(
                        ownerName = myName,
                        defense = newDefense,
                        touches = updatedTouches,
                        touchNames = updatedNames,
                        lastUpdated = now
                    )
                    Pair(TurfResult("FORTIFIED", 15, newDefense), turf)
                } else {
                    // Stepping on a rival's turf chips -1 off their defense score
                    val remainingDefense = existing.defense - 1
                    if (remainingDefense <= 0) {
                        // Defense broken, you own it now
                        tx.update(
                            sectorRef,
                            mapOf(
                                "ownerUid" to myUid,
                                "ownerName" to myName,
                                "defense" to 1,
                                "touches" to updatedTouches,
                                "touchNames" to updatedNames,
                                "lastUpdated" to now
                            )
                        )

                        // Notify the previous owner's Feed that they lost this territory
                        if (existing.ownerUid.isNotEmpty() && existing.ownerUid != myUid) {
                            val lostRef = db.collection("users")
                                .document(existing.ownerUid)
                                .collection("lost_tiles")
                                .document(cellId)
                            tx.set(
                                lostRef,
                                mapOf(
                                    "cellId" to cellId,
                                    "capturedByName" to myName,
                                    "capturedAt" to now
                                )
                            )
                        }

                        val turf = existing.copy(
                            ownerUid = myUid,
                            ownerName = myName,
                            defense = 1,
                            touches = updatedTouches,
                            touchNames = updatedNames,
                            lastUpdated = now
                        )
                        Pair(TurfResult("CAPTURED", 150, 1, existing.ownerName), turf)
                    } else {
                        // Weakened their stronghold, still owned by rival
                        tx.update(
                            sectorRef,
                            mapOf(
                                "defense" to remainingDefense,
                                "touches" to updatedTouches,
                                "touchNames" to updatedNames,
                                "lastUpdated" to now
                            )
                        )
                        val turf = existing.copy(
                            defense = remainingDefense,
                            touches = updatedTouches,
                            touchNames = updatedNames,
                            lastUpdated = now
                        )
                        Pair(TurfResult("RAIDED", 50, remainingDefense, existing.ownerName), turf)
                    }
                }
            }.await()

            // If you captured/reclaimed this square, remove it from your own lost_tiles alerts
            if (outcome.first.action == "CAPTURED" || outcome.first.action == "CLAIMED") {
                db.collection("users").document(myUid)
                    .collection("lost_tiles")
                    .document(cellId)
                    .delete()
            }

            outcome
        } catch (e: Exception) {
            Pair(TurfResult("COOLDOWN", 0, 1), null)
        }
    }

    private fun parseSectorDoc(cellId: String, data: Map<String, Any>): SectorTurf {
        val rawTouches = data["touches"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val touches = rawTouches.mapNotNull { (k, v) ->
            val uid = k as? String ?: return@mapNotNull null
            val count = (v as? Number)?.toInt() ?: return@mapNotNull null
            uid to count
        }.toMap()

        val rawNames = data["touchNames"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val touchNames = rawNames.mapNotNull { (k, v) ->
            val uid = k as? String ?: return@mapNotNull null
            val name = v as? String ?: return@mapNotNull null
            uid to name
        }.toMap()

        return SectorTurf(
            cellId = cellId,
            ownerUid = data["ownerUid"] as? String ?: "",
            ownerName = data["ownerName"] as? String ?: "Explorer",
            defense = (data["defense"] as? Number)?.toInt() ?: 1,
            touches = touches,
            touchNames = touchNames,
            lastUpdated = (data["lastUpdated"] as? Number)?.toLong() ?: 0L
        )
    }

    // Backfill any of the user's already-visited squares into the global sectors collection
    // (only if nobody else has claimed that square yet)
    suspend fun seedSectorsFromVisitedCells(
        visited: Map<String, CellData>,
        existingSectors: Map<String, SectorTurf>
    ): Map<String, SectorTurf> {
        val user = auth.currentUser ?: return existingSectors
        val myUid = user.uid
        val myName = getCurrentUserProfile()?.username ?: user.displayName ?: "Explorer"

        val missingCells = visited.filterKeys { it !in existingSectors }
        if (missingCells.isEmpty()) return existingSectors

        val updatedMap = existingSectors.toMutableMap()
        val now = System.currentTimeMillis()

        for ((cellId, cellData) in missingCells) {
            val touches = mapOf(myUid to cellData.visitCount)
            val touchNames = mapOf(myUid to myName)
            val data = mapOf(
                "cellId" to cellId,
                "ownerUid" to myUid,
                "ownerName" to myName,
                "defense" to cellData.visitCount,
                "touches" to touches,
                "touchNames" to touchNames,
                "lastUpdated" to cellData.lastVisitedTimestamp
            )
            try {
                db.collection("sectors").document(cellId).set(data).await()
                updatedMap[cellId] = SectorTurf(
                    cellId = cellId,
                    ownerUid = myUid,
                    ownerName = myName,
                    defense = cellData.visitCount,
                    touches = touches,
                    touchNames = touchNames,
                    lastUpdated = now
                )
            } catch (_: Exception) {
            }
        }
        return updatedMap
    }
}