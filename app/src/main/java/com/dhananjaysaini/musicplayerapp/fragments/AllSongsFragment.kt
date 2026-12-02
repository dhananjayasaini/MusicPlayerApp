package com.dhananjaysaini.musicplayerapp.fragments

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.LinearLayoutManager
import com.dhananjaysaini.musicplayerapp.activities.PlayerActivity
import com.dhananjaysaini.musicplayerapp.adapter.AllSongsAdapter
import com.dhananjaysaini.musicplayerapp.constants.Constants
import com.dhananjaysaini.musicplayerapp.databinding.FragmentAllSongsBinding
import com.dhananjaysaini.musicplayerapp.model.Music
import com.dhananjaysaini.musicplayerapp.model.SongMenuConfig
import com.dhananjaysaini.musicplayerapp.service.MusicService
import com.dhananjaysaini.musicplayerapp.utils.BackgroundPlaybackPermissionHelper
import com.dhananjaysaini.musicplayerapp.utils.DeleteManager
import com.dhananjaysaini.musicplayerapp.utils.FavouriteManager
import com.dhananjaysaini.musicplayerapp.utils.HomeScrollHelper
import com.dhananjaysaini.musicplayerapp.utils.HomeScrollable
import com.dhananjaysaini.musicplayerapp.utils.LocaleHelper
import com.dhananjaysaini.musicplayerapp.utils.SongOptionsBottomSheet
import com.dhananjaysaini.musicplayerapp.utils.ThemeManager
import com.dhananjaysaini.musicplayerapp.viewmodel.MainViewModel

open class AllSongsFragment : Fragment(), HomeScrollable {

    private lateinit var binding: FragmentAllSongsBinding
    private lateinit var allSongsAdapter: AllSongsAdapter
    private val mainViewModel: MainViewModel by activityViewModels()
    private var appBarOffset: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        allSongsAdapter = AllSongsAdapter(requireContext(), ArrayList())

        binding = FragmentAllSongsBinding.inflate(inflater, container, false)
        return binding.root

    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupRecyclerView()
        setupButtons()
        observeSongs()

        allSongsAdapter.onMenuClick = { song, pos ->

            val isFav = FavouriteManager.isFavourite(song)

            val config = SongMenuConfig(
                play = true,
                playNext = true,
                addToQueue = true,
                delete = true,
                edit = true,
                addToFav = !isFav,
                removeFromFav = isFav,
                addToPlaylist = true,
                share = true
            )

            val sheet = SongOptionsBottomSheet(song, pos, config)
            sheet.onSongHidden = { s ->
                val current = mainViewModel.musicListLiveData.value ?: arrayListOf()
                current.removeAll { it.id == s.id }
                mainViewModel.musicListLiveData.value = current
            }
            sheet.show(parentFragmentManager, "song_menu")
        }
    }

    private fun setupButtons() {
        binding.btnShuffleAll.setOnClickListener {
            val list = mainViewModel.musicListLiveData.value
            if (!list.isNullOrEmpty()) {
                val shuffled = ArrayList(list)
                shuffled.shuffle()
                playSong(shuffled, 0)
            }
        }

        binding.btnPlayAll.setOnClickListener {
            val list = mainViewModel.musicListLiveData.value
            if (!list.isNullOrEmpty()) {
                val sorted = com.dhananjaysaini.musicplayerapp.utils.SongSortManager.sortSongs(list, requireContext())
                playSong(ArrayList(sorted), 0)
            }
        }

        binding.btnSortSongs.setOnClickListener {
            val sortSheet = com.dhananjaysaini.musicplayerapp.utils.SortSongsBottomSheet()
            sortSheet.onSortApplied = {
                val currentList = mainViewModel.musicListLiveData.value ?: emptyList()
                val sorted = com.dhananjaysaini.musicplayerapp.utils.SongSortManager.sortSongs(currentList, requireContext())
                allSongsAdapter.updateList(ArrayList(sorted))
            }
            sortSheet.show(parentFragmentManager, "SortSongsBottomSheet")
        }

        binding.btnSelectSongs.setOnClickListener {
            val currentList = mainViewModel.musicListLiveData.value ?: emptyList()
            val sorted = com.dhananjaysaini.musicplayerapp.utils.SongSortManager.sortSongs(currentList, requireContext())
            val selectSheet = com.dhananjaysaini.musicplayerapp.utils.SelectSongsBottomSheet.newInstance(ArrayList(sorted))
            selectSheet.show(parentFragmentManager, "SelectSongsBottomSheet")
        }
    }

    private fun setupRecyclerView() {
        allSongsAdapter = AllSongsAdapter(requireContext(), ArrayList())
        allSongsAdapter.attachLifecycle(viewLifecycleOwner)

        binding.musicRV.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@AllSongsFragment.allSongsAdapter
            setHasFixedSize(true)
            setItemViewCacheSize(20)
        }

        HomeScrollHelper.attach(this, binding.appBarSongs, binding.musicRV) { offset ->
            appBarOffset = offset
        }

        allSongsAdapter.onItemClick = { list, position ->
            playSong(list, position)
        }
    }

    override fun isScrolledDown(): Boolean {
        return ::binding.isInitialized && (appBarOffset != 0 || binding.musicRV.canScrollVertically(-1))
    }

    private fun observeSongs() {
        mainViewModel.musicListLiveData.observe(viewLifecycleOwner) { list ->
            val sorted = com.dhananjaysaini.musicplayerapp.utils.SongSortManager.sortSongs(list, requireContext())
            allSongsAdapter.updateList(ArrayList(sorted))

            binding.totalSongsTv.text = LocaleHelper.getSongCountString(requireContext(), sorted.size)
        }
    }

    fun playSong(list: ArrayList<Music>, position: Int) {
        val mainActivity = activity as? com.dhananjaysaini.musicplayerapp.activities.MainActivity
        if (mainActivity != null) {
            mainActivity.playAudioTrack(list, position)
            return
        }
        val act = activity ?: return
        if (!com.dhananjaysaini.musicplayerapp.utils.BackgroundPlaybackPermissionHelper.isPermissionGranted(act)) {
            com.dhananjaysaini.musicplayerapp.utils.BackgroundPlaybackPermissionHelper.checkAndRequestOnAudioClick(act) {
                executeDirectPlay(list, position)
            }
            return
        }
        executeDirectPlay(list, position)
    }

    private fun executeDirectPlay(list: ArrayList<Music>, position: Int) {
        MusicService.playlist = ArrayList(list)
        MusicService.position = position

        requireContext().startService(
            Intent(requireContext(), MusicService::class.java).apply {
                action = Constants.ACTION_PLAY_AT
                putExtra("songPosition", position)
            }
        )

        requireContext().sendBroadcast(
            Intent("SHOW_MINI_PLAYER").setPackage(requireContext().packageName)
        )

        startActivity(Intent(requireContext(), PlayerActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        ThemeManager.applyThemeToActivity(requireActivity())
        allSongsAdapter.updatePlayingState(
            MusicService.song?.id,
            MusicService.mediaPlayer?.isPlaying == true
        )
    }

}