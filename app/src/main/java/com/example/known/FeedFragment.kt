package com.example.known

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import java.util.Locale

class FeedFragment : Fragment() {

    private lateinit var rvLeaderboard: RecyclerView
    private lateinit var progressLeaderboard: ProgressBar
    private lateinit var tvEmptyLeaderboard: TextView
    private lateinit var tvRefresh: TextView
    private lateinit var btnOpenMapHvz: MaterialButton

    // Turf Mode toggle views
    private lateinit var cardTurfMode: MaterialCardView
    private lateinit var tvTurfBadge: TextView
    private lateinit var tvTurfModeDesc: TextView
    private lateinit var switchTurfMode: MaterialSwitch

    // Turf Lost alert views
    private lateinit var cardLostTiles: MaterialCardView
    private lateinit var containerLostTiles: LinearLayout

    // Daily Bounty views
    private lateinit var cardDailyQuest: MaterialCardView
    private lateinit var tvQuestBadge: TextView
    private lateinit var tvQuestReward: TextView
    private lateinit var tvQuestTitle: TextView
    private lateinit var tvQuestDesc: TextView
    private lateinit var progressDailyQuest: LinearProgressIndicator
    private lateinit var tvQuestCounter: TextView

    // Whenever someone taps a row on the leaderboard,
    // check their unit preference and pop open their stats sheet
    private val adapter = LeaderboardAdapter { player, isMe ->
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        val useMiles = prefs.getBoolean("use_miles", true)

        showPlayerDetailsBottomSheet(
            username = if (isMe) "${player.username} (You)" else player.username,
            totalXp = player.totalXp,
            zonesUnlocked = player.zonesUnlocked,
            milesLogged = player.milesLogged,
            isPublicStats = player.isPublicStats || isMe,
            useMiles = useMiles
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_feed, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        rvLeaderboard = view.findViewById(R.id.rv_leaderboard)
        progressLeaderboard = view.findViewById(R.id.progress_leaderboard)
        tvEmptyLeaderboard = view.findViewById(R.id.tv_empty_leaderboard)
        tvRefresh = view.findViewById(R.id.tv_refresh_leaderboard)
        btnOpenMapHvz = view.findViewById(R.id.btn_open_map_hvz)

        // Bind Turf Mode card views
        cardTurfMode = view.findViewById(R.id.card_turf_mode)
        tvTurfBadge = view.findViewById(R.id.tv_turf_badge)
        tvTurfModeDesc = view.findViewById(R.id.tv_turf_mode_desc)
        switchTurfMode = view.findViewById(R.id.switch_turf_mode)

        // Bind Turf Lost alerts card views
        cardLostTiles = view.findViewById(R.id.card_lost_tiles)
        containerLostTiles = view.findViewById(R.id.container_lost_tiles)

        // Bind Daily Bounty card views
        cardDailyQuest = view.findViewById(R.id.card_daily_quest)
        tvQuestBadge = view.findViewById(R.id.tv_quest_badge)
        tvQuestReward = view.findViewById(R.id.tv_quest_reward)
        tvQuestTitle = view.findViewById(R.id.tv_quest_title)
        tvQuestDesc = view.findViewById(R.id.tv_quest_desc)
        progressDailyQuest = view.findViewById(R.id.progress_daily_quest)
        tvQuestCounter = view.findViewById(R.id.tv_quest_counter)

        setupTurfModeToggle()

        rvLeaderboard.layoutManager = LinearLayoutManager(requireContext())
        rvLeaderboard.adapter = adapter
        rvLeaderboard.addItemDecoration(
            DividerItemDecoration(requireContext(), DividerItemDecoration.VERTICAL)
        )

        // Tapping either the Daily Bounty card or the Explore button jumps straight over to the Map tab
        val navigateToMap = View.OnClickListener {
            val bottomNav = requireActivity().findViewById<BottomNavigationView>(R.id.bottomNav)
            bottomNav?.selectedItemId = R.id.map
        }

        btnOpenMapHvz.setOnClickListener(navigateToMap)
        cardDailyQuest.setOnClickListener(navigateToMap)

        tvRefresh.setOnClickListener {
            loadLeaderboard()
            loadLostTiles()
        }

        bindDailyQuest()
        loadLostTiles()
        loadLeaderboard()
    }

    // Sync the opt-in Turf Wars toggle with SharedPreferences
    private fun setupTurfModeToggle() {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean("turf_mode_enabled", false)
        switchTurfMode.isChecked = enabled
        updateTurfModeCardText(enabled)

        // Tapping anywhere on the card also toggles the switch
        cardTurfMode.setOnClickListener {
            switchTurfMode.toggle()
        }

        switchTurfMode.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("turf_mode_enabled", isChecked).apply()
            updateTurfModeCardText(isChecked)
            loadLostTiles()
        }
    }

    private fun updateTurfModeCardText(enabled: Boolean) {
        if (enabled) {
            tvTurfBadge.text = "ACTIVE ON MAP"
            tvTurfModeDesc.text = "On — rival turf shows in red. Walk into tiles to fortify or capture."
        } else {
            tvTurfBadge.text = "OPTIONAL MODE"
            tvTurfModeDesc.text = "Off — map shows only your personal exploration."
        }
    }

    // Load any territories captured by rivals and allow tapping to jump straight to that square
    private fun loadLostTiles() {
        val prefs = requireContext().getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
        val turfEnabled = prefs.getBoolean("turf_mode_enabled", false)

        if (!turfEnabled) {
            cardLostTiles.visibility = View.GONE
            return
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val lostList = FirebaseRepository.getLostTiles()
            if (lostList.isEmpty()) {
                cardLostTiles.visibility = View.GONE
                return@launch
            }

            cardLostTiles.visibility = View.VISIBLE
            containerLostTiles.removeAllViews()

            for (alert in lostList) {
                val row = TextView(requireContext()).apply {
                    text = "${alert.capturedByName} captured one of your territories  →"
                    setTextColor(
                        MaterialColors.getColor(
                            this,
                            com.google.android.material.R.attr.colorOnErrorContainer,
                            Color.WHITE
                        )
                    )
                    textSize = 14f
                    setPadding(0, 12, 0, 12)
                    setOnClickListener {
                        prefs.edit().putString("focus_cell_id", alert.cellId).apply()
                        val bottomNav = requireActivity().findViewById<BottomNavigationView>(R.id.bottomNav)
                        bottomNav?.selectedItemId = R.id.map
                    }
                }
                containerLostTiles.addView(row)
            }
        }
    }

    // Re-sync the quest progress bar and lost tiles every time you come back to this tab from the map
    override fun onResume() {
        super.onResume()
        bindDailyQuest()
        loadLostTiles()
    }

    private fun bindDailyQuest() {
        val quest = DailyQuestManager.getTodayQuest(requireContext())

        tvQuestTitle.text = quest.title
        tvQuestDesc.text = quest.description
        progressDailyQuest.max = quest.target
        progressDailyQuest.progress = quest.progress

        if (quest.isCompleted) {
            tvQuestBadge.text = "BOUNTY CLAIMED"
            tvQuestReward.text = "✓ Done"
            tvQuestCounter.text = "${quest.target} / ${quest.target}"
        } else {
            tvQuestBadge.text = "TODAY'S OBJECTIVE"
            tvQuestReward.text = "+${quest.xpReward} XP"
            tvQuestCounter.text = "${quest.progress} / ${quest.target}"
        }
    }

    // Pull the top 15 players from Firestore and feed them into the RecyclerView
    private fun loadLeaderboard() {
        progressLeaderboard.visibility = View.VISIBLE
        tvEmptyLeaderboard.visibility = View.GONE

        viewLifecycleOwner.lifecycleScope.launch {
            val players = FirebaseRepository.getTopLeaderboard(limit = 15)
            progressLeaderboard.visibility = View.GONE

            if (players.isEmpty()) {
                tvEmptyLeaderboard.visibility = View.VISIBLE
                rvLeaderboard.visibility = View.GONE
            } else {
                tvEmptyLeaderboard.visibility = View.GONE
                rvLeaderboard.visibility = View.VISIBLE
                val useMiles = requireContext()
                    .getSharedPreferences("known_prefs", Context.MODE_PRIVATE)
                    .getBoolean("use_miles", true)
                adapter.submitList(players, FirebaseRepository.getCurrentUser()?.uid, useMiles)
            }
        }
    }

    // show the details (only useful ones) of other members on the leaderboard
    private fun showPlayerDetailsBottomSheet(
        username: String,
        totalXp: Long,
        zonesUnlocked: Long,
        milesLogged: Double,
        isPublicStats: Boolean,
        useMiles: Boolean = true
    ) {
        val dialog = BottomSheetDialog(requireContext())
        val sheetView = layoutInflater.inflate(R.layout.bottom_sheet_details, null)

        val tvTitle = sheetView.findViewById<TextView>(R.id.tv_sheet_title)
        val tvSubtitle = sheetView.findViewById<TextView>(R.id.tv_sheet_subtitle)
        val tvRow1Label = sheetView.findViewById<TextView>(R.id.tv_row1_label)
        val tvRow1Value = sheetView.findViewById<TextView>(R.id.tv_row1_value)
        val tvRow2Label = sheetView.findViewById<TextView>(R.id.tv_row2_label)
        val tvRow2Value = sheetView.findViewById<TextView>(R.id.tv_row2_value)

        val level = (totalXp / 1000) + 1
        tvTitle.text = username
        tvSubtitle.text = String.format(Locale.US, "Level %d • %,d XP", level, totalXp)

        // Since there's a toggle to hide details on the leaderboard, this handles that.
        if (isPublicStats) {
            tvRow1Label.text = "Sectors Explored"
            tvRow1Value.text = "$zonesUnlocked"

            tvRow2Label.text = "Distance Logged"
            tvRow2Value.text = if (useMiles) {
                String.format(Locale.US, "%.1f mi", milesLogged)
            } else {
                String.format(Locale.US, "%.1f km", milesLogged * 1.60934)
            }
        } else {
            tvRow1Label.text = "Detailed Stats"
            tvRow1Value.text = "Private"

            tvRow2Label.text = "Visibility"
            tvRow2Value.text = "Hidden by player"
        }

        dialog.setContentView(sheetView)
        dialog.show()
    }

    private class LeaderboardAdapter(
        private val onPlayerClick: (UserProfile, Boolean) -> Unit
    ) : RecyclerView.Adapter<LeaderboardAdapter.ViewHolder>() {

        private var items: List<UserProfile> = emptyList()
        private var currentUserUid: String? = null
        private var useMiles: Boolean = true

        fun submitList(newItems: List<UserProfile>, myUid: String?, useMiles: Boolean) {
            items = newItems
            currentUserUid = myUid
            this.useMiles = useMiles
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.leaderboard, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val player = items[position]
            val rank = position + 1
            val isMe = player.uid == currentUserUid

            holder.tvRank.text = "#$rank"
            holder.tvPlayerName.text = if (isMe) "${player.username} (You)" else player.username
            holder.tvPlayerXp.text = String.format(Locale.US, "%,d XP", player.totalXp)

            holder.tvPlayerSubstats.text = if (player.isPublicStats || isMe) {
                val distText = if (useMiles) {
                    String.format(Locale.US, "%.1f mi", player.milesLogged)
                } else {
                    String.format(Locale.US, "%.1f km", player.milesLogged * 1.60934)
                }
                String.format(Locale.US, "%d zones • %s", player.zonesUnlocked, distText)
            } else {
                "Stats hidden by explorer"
            }

            // Highlight your own row and adjust text contrast so everything stays readable
            val highlightColor = MaterialColors.getColor(
                holder.itemView,
                com.google.android.material.R.attr.colorSecondaryContainer,
                Color.TRANSPARENT
            )
            val textColor = MaterialColors.getColor(
                holder.itemView,
                if (isMe) com.google.android.material.R.attr.colorOnSecondaryContainer
                else com.google.android.material.R.attr.colorOnSurface,
                Color.WHITE
            )
            val subtextColor = MaterialColors.getColor(
                holder.itemView,
                if (isMe) com.google.android.material.R.attr.colorOnSecondaryContainer
                else com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.LTGRAY
            )

            holder.itemView.setBackgroundColor(if (isMe) highlightColor else Color.TRANSPARENT)
            holder.tvPlayerName.setTextColor(textColor)
            holder.tvPlayerXp.setTextColor(textColor)
            holder.tvPlayerSubstats.setTextColor(subtextColor)

            holder.itemView.setOnClickListener {
                onPlayerClick(player, isMe)
            }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tvRank: TextView = view.findViewById(R.id.tv_rank)
            val tvPlayerName: TextView = view.findViewById(R.id.tv_player_name)
            val tvPlayerSubstats: TextView = view.findViewById(R.id.tv_player_substats)
            val tvPlayerXp: TextView = view.findViewById(R.id.tv_player_xp)
        }
    }
}