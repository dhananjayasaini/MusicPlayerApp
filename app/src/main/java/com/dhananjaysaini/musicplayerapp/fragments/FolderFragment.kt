package com.dhananjaysaini.musicplayerapp.fragments

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.dhananjaysaini.musicplayerapp.R
import com.dhananjaysaini.musicplayerapp.activities.FolderSongsActivity
import com.dhananjaysaini.musicplayerapp.adapter.FolderAdapter
import com.dhananjaysaini.musicplayerapp.databinding.FragmentFolderBinding
import com.dhananjaysaini.musicplayerapp.model.CategoryItemData
import com.dhananjaysaini.musicplayerapp.model.CategoryType
import com.dhananjaysaini.musicplayerapp.model.SongFolder
import com.dhananjaysaini.musicplayerapp.service.MusicService
import com.dhananjaysaini.musicplayerapp.utils.HiddenSongManager
import com.dhananjaysaini.musicplayerapp.utils.HomeScrollHelper
import com.dhananjaysaini.musicplayerapp.utils.HomeScrollable
import com.dhananjaysaini.musicplayerapp.utils.LocaleHelper
import com.dhananjaysaini.musicplayerapp.utils.PlaylistFolderOptionsBottomSheet
import com.dhananjaysaini.musicplayerapp.utils.SelectCategoryBottomSheet
import com.dhananjaysaini.musicplayerapp.utils.SongSortManager
import com.dhananjaysaini.musicplayerapp.utils.SortSongsBottomSheet
import com.dhananjaysaini.musicplayerapp.viewmodel.FolderViewModel
import com.dhananjaysaini.musicplayerapp.viewmodel.MainViewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class FolderFragment : Fragment(R.layout.fragment_folder), HomeScrollable {

    private lateinit var binding: FragmentFolderBinding
    private lateinit var folderAdapter: FolderAdapter
    private lateinit var folderViewModel: FolderViewModel
    private lateinit var mainViewModel: MainViewModel
    private var currentFolders: List<SongFolder> = emptyList()
    private var appBarOffset: Int = 0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding = FragmentFolderBinding.bind(view)

        folderViewModel = ViewModelProvider(this).get(FolderViewModel::class.java)
        mainViewModel = ViewModelProvider(requireActivity()).get(MainViewModel::class.java)
        folderAdapter = FolderAdapter(mutableListOf())

        val recycler = binding.folderRecycler
        recycler.layoutManager = LinearLayoutManager(requireContext())
        recycler.adapter = folderAdapter

        HomeScrollHelper.attach(this, binding.appBarFolders, recycler) { offset ->
            appBarOffset = offset
        }

        folderViewModel.folders.observe(viewLifecycleOwner) {
            currentFolders = it
            val sorted = applyFolderSort(it)
            folderAdapter.update(sorted)
            binding.totalFolder.text = LocaleHelper.getFolderCountString(requireContext(), sorted.size)
        }
        folderViewModel.loadFolders(requireContext())

        setupActionButtons()
        openFolderSongs()
        setupFolderMenu()
    }

    override fun isScrolledDown(): Boolean {
        return ::binding.isInitialized && (appBarOffset != 0 || binding.folderRecycler.canScrollVertically(-1))
    }

    private fun applyFolderSort(folders: List<SongFolder>): List<SongFolder> {
        val type = SongSortManager.getSortType(requireContext())
        val order = SongSortManager.getSortOrder(requireContext())
        val sorted = when (type) {
            SongSortManager.SortType.SIZE, SongSortManager.SortType.PLAY_COUNT -> {
                folders.sortedBy { it.songCount }
            }
            SongSortManager.SortType.RANDOM -> folders.shuffled()
            else -> folders.sortedBy { it.name.lowercase() }
        }
        return if (type == SongSortManager.SortType.RANDOM) {
            sorted
        } else if (order == SongSortManager.SortOrder.DESCENDING) {
            sorted.reversed()
        } else {
            sorted
        }
    }

    private fun setupActionButtons() {
        binding.btnSortFolders.setOnClickListener {
            val sortSheet = SortSongsBottomSheet()
            sortSheet.onSortApplied = {
                val sorted = applyFolderSort(currentFolders)
                folderAdapter.update(sorted)
            }
            sortSheet.show(parentFragmentManager, "SortSongsBottomSheet")
        }

        binding.btnSelectSongs.setOnClickListener {
            val items = currentFolders.map { folder ->
                CategoryItemData(
                    id = folder.path,
                    title = folder.name,
                    subtitle = LocaleHelper.getSongCountString(requireContext(), folder.songCount),
                    count = folder.songCount,
                    iconRes = R.drawable.ic_neon_folder
                )
            }
            val selectSheet = SelectCategoryBottomSheet.newInstance(CategoryType.FOLDER, ArrayList(items))
            selectSheet.onCategoryItemsChanged = {
                folderViewModel.loadFolders(requireContext())
            }
            selectSheet.show(parentFragmentManager, "SelectFoldersBottomSheet")
        }
    }

    private fun openFolderSongs() {
        folderAdapter.onItemClick = { folder ->
            val intent = Intent(requireContext(), FolderSongsActivity::class.java).apply {
                putExtra("folderPath", folder.path)
                putExtra("folderName", folder.name)
                putExtra("playlistName", folder.name)
            }
            startActivity(intent)
        }
    }

    private fun setupFolderMenu() {
        folderAdapter.onMenuClick = { folder, _ ->
            val allSongs = MusicService.allSongs.ifEmpty {
                try {
                    ViewModelProvider(requireActivity()).get(MainViewModel::class.java).musicListLiveData.value ?: emptyList()
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val folderSongs = allSongs.filter { it.path.startsWith(folder.path) }
            val sheet = PlaylistFolderOptionsBottomSheet.newInstance(
                title = folder.name,
                iconRes = R.drawable.ic_neon_folder,
                bgDrawableRes = R.drawable.bg_dialog_playlist_icon,
                songs = folderSongs,
                isCustomPlaylist = false,
                showHideFolder = true
            )
            sheet.onHideFolderClick = {
                confirmHideFolder(folder)
            }
            sheet.show(parentFragmentManager, "folder_options_${folder.name}")
        }
    }

    private fun confirmHideFolder(folder: SongFolder) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.hide_folder_dialog_title)
            .setMessage(getString(R.string.hide_folder_dialog_msg, folder.name))
            .setPositiveButton(R.string.action_hide_folder) { _, _ ->
                HiddenSongManager.hideFolder(requireContext(), folder.path)
                folderViewModel.loadFolders(requireContext())
                try {
                    val mainVM = ViewModelProvider(requireActivity()).get(MainViewModel::class.java)
                    mainVM.loadMusic(requireContext(), force = true)
                } catch (e: Exception) {
                    // Ignore
                }
                Toast.makeText(requireContext(), getString(R.string.toast_folder_hidden), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }
}
