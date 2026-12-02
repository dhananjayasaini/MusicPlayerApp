package com.dhananjaysaini.musicplayerapp.fragments

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dhananjaysaini.musicplayerapp.R
import com.dhananjaysaini.musicplayerapp.activities.AlbumSongsActivity
import com.dhananjaysaini.musicplayerapp.adapter.AlbumAdapter
import com.dhananjaysaini.musicplayerapp.databinding.FragmentAlbumBinding
import com.dhananjaysaini.musicplayerapp.model.CategoryItemData
import com.dhananjaysaini.musicplayerapp.model.CategoryType
import com.dhananjaysaini.musicplayerapp.model.MusicArtist
import com.dhananjaysaini.musicplayerapp.service.MusicService
import com.dhananjaysaini.musicplayerapp.utils.AlbumOptionsBottomSheet
import com.dhananjaysaini.musicplayerapp.utils.HomeScrollHelper
import com.dhananjaysaini.musicplayerapp.utils.HomeScrollable
import com.dhananjaysaini.musicplayerapp.utils.LocaleHelper
import com.dhananjaysaini.musicplayerapp.utils.SelectCategoryBottomSheet
import com.dhananjaysaini.musicplayerapp.utils.SongSortManager
import com.dhananjaysaini.musicplayerapp.utils.SortSongsBottomSheet
import com.dhananjaysaini.musicplayerapp.viewmodel.MainViewModel

class AlbumFragment : Fragment(R.layout.fragment_album), HomeScrollable {

    private lateinit var binding: FragmentAlbumBinding
    private lateinit var albumAdapter: AlbumAdapter
    private lateinit var mainViewModel: MainViewModel
    private var rawAlbums: List<MusicArtist> = emptyList()
    private var appBarOffset: Int = 0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding = FragmentAlbumBinding.bind(view)

        albumAdapter = AlbumAdapter(mutableListOf())

        mainViewModel = ViewModelProvider(requireActivity()).get(MainViewModel::class.java)

        val recycler = view.findViewById<RecyclerView>(R.id.artistRecycler)
        recycler.layoutManager = GridLayoutManager(requireContext(), 2)
        recycler.adapter = albumAdapter

        HomeScrollHelper.attach(this, binding.appBarAlbums, recycler) { offset ->
            appBarOffset = offset
        }

        albumAdapter.onItemClick = { artist ->
            startActivity(
                Intent(requireContext(), AlbumSongsActivity::class.java).apply {
                    putExtra("albumName", artist.name)
                }
            )
        }

        albumAdapter.onMenuClick = { album, _ ->
            val allSongs = mainViewModel.musicListLiveData.value ?: MusicService.allSongs
            val unknownAlbum = getString(R.string.unknown_album)
            val albumSongs = allSongs.filter { (it.album ?: unknownAlbum) == album.name }
            val artistName = album.artistName ?: albumSongs.firstOrNull()?.artist ?: "<unknown>"

            val sheet = AlbumOptionsBottomSheet.newInstance(
                albumName = album.name,
                artistName = artistName,
                artUri = album.artUri,
                songs = albumSongs
            )
            sheet.onAlbumCoverChanged = { _, _ ->
                albumAdapter.notifyDataSetChanged()
            }
            sheet.show(parentFragmentManager, "album_options_${album.name}")
        }

        setupActionButtons()

        mainViewModel.musicListLiveData.observe(viewLifecycleOwner) { songs ->
            val unknownAlbum = getString(R.string.unknown_album)
            rawAlbums = songs
                .groupBy { it.album ?: unknownAlbum }
                .map { (name, list) ->
                    val artist = list.firstOrNull()?.artist ?: "<unknown>"
                    MusicArtist(name, list.size, list.firstOrNull()?.artUri, artist)
                }

            val sorted = applyAlbumSort(rawAlbums)
            albumAdapter.update(sorted)

            binding.totalArtist.text = LocaleHelper.getAlbumCountString(requireContext(), sorted.size)
        }
    }

    override fun isScrolledDown(): Boolean {
        return ::binding.isInitialized && (appBarOffset != 0 || binding.artistRecycler.canScrollVertically(-1))
    }

    private fun applyAlbumSort(albums: List<MusicArtist>): List<MusicArtist> {
        val type = SongSortManager.getSortType(requireContext())
        val order = SongSortManager.getSortOrder(requireContext())
        val sorted = when (type) {
            SongSortManager.SortType.ARTIST_NAME -> albums.sortedBy { (it.artistName ?: "").lowercase() }
            SongSortManager.SortType.SIZE, SongSortManager.SortType.PLAY_COUNT -> albums.sortedBy { it.songCount }
            SongSortManager.SortType.RANDOM -> albums.shuffled()
            else -> albums.sortedBy { it.name.lowercase() }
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
        binding.btnSortAlbums.setOnClickListener {
            val sortSheet = SortSongsBottomSheet()
            sortSheet.onSortApplied = {
                val sorted = applyAlbumSort(rawAlbums)
                albumAdapter.update(sorted)
            }
            sortSheet.show(parentFragmentManager, "SortSongsBottomSheet")
        }

        binding.btnSelectSongs.setOnClickListener {
            val items = rawAlbums.map { album ->
                val unknownArtist = getString(R.string.unknown_artist)
                val artist = album.artistName ?: unknownArtist
                CategoryItemData(
                    id = album.name,
                    title = album.name,
                    subtitle = "$artist • ${LocaleHelper.getSongCountString(requireContext(), album.songCount)}",
                    count = album.songCount,
                    artUri = album.artUri,
                    iconRes = R.drawable.ic_neon_album
                )
            }
            val selectSheet = SelectCategoryBottomSheet.newInstance(CategoryType.ALBUM, ArrayList(items))
            selectSheet.onCategoryItemsChanged = {
                mainViewModel.loadMusic(requireContext(), force = true)
            }
            selectSheet.show(parentFragmentManager, "SelectAlbumsBottomSheet")
        }
    }
}
