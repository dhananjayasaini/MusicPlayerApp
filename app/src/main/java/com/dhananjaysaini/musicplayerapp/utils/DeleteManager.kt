package com.dhananjaysaini.musicplayerapp.utils

import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.widget.Toast
import com.dhananjaysaini.musicplayerapp.R
import com.dhananjaysaini.musicplayerapp.database.MusicDatabase
import com.dhananjaysaini.musicplayerapp.model.FavouriteEntity
import com.dhananjaysaini.musicplayerapp.model.Music
import com.dhananjaysaini.musicplayerapp.service.MusicService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

object DeleteManager {
    const val DELETE_REQUEST_CODE = 1001

    private var pendingDeletedSongs: List<Music> = emptyList()

    @Volatile
    private var needsMusicReload: Boolean = false

    fun consumeNeedsMusicReload(): Boolean {
        val flag = needsMusicReload
        needsMusicReload = false
        return flag
    }

    fun deleteSong(
        activity: Activity,
        song: Music,
        onSyncDeleted: ((List<Music>) -> Unit)? = null
    ) {
        deleteSongs(activity, listOf(song), onSyncDeleted)
    }

    fun deleteSongs(
        activity: Activity,
        songs: List<Music>,
        onSyncDeleted: ((List<Music>) -> Unit)? = null
    ) {
        if (songs.isEmpty()) return

        val validPairs = songs.mapNotNull { song ->
            val idLong = song.id.toLongOrNull() ?: return@mapNotNull null
            song to ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, idLong)
        }

        if (validPairs.isEmpty()) {
            Toast.makeText(activity, activity.getString(R.string.toast_unable_to_delete), Toast.LENGTH_SHORT).show()
            return
        }

        val targetSongs = validPairs.map { it.first }
        val uris = validPairs.map { it.second }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pendingDeletedSongs = targetSongs
                val intentSender = MediaStore.createDeleteRequest(
                    activity.contentResolver,
                    uris
                ).intentSender

                activity.startIntentSenderForResult(
                    intentSender,
                    DELETE_REQUEST_CODE,
                    null,
                    0,
                    0,
                    0
                )
            } else {
                var deletedCount = 0
                for (uri in uris) {
                    deletedCount += activity.contentResolver.delete(uri, null, null)
                }
                if (deletedCount > 0) {
                    finalizeSongDeletion(activity, targetSongs)
                    Toast.makeText(activity, activity.getString(R.string.toast_song_deleted), Toast.LENGTH_SHORT).show()
                    onSyncDeleted?.invoke(targetSongs)
                } else {
                    Toast.makeText(activity, activity.getString(R.string.toast_unable_to_delete), Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            pendingDeletedSongs = emptyList()
            Toast.makeText(activity, activity.getString(R.string.toast_unable_to_delete), Toast.LENGTH_SHORT).show()
        }
    }

    fun handleActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        onDeleted: ((List<Music>) -> Unit)? = null
    ): Boolean {
        if (requestCode != DELETE_REQUEST_CODE) return false

        val deletedSongs = pendingDeletedSongs
        pendingDeletedSongs = emptyList()

        if (resultCode == Activity.RESULT_OK) {
            finalizeSongDeletion(activity, deletedSongs)
            Toast.makeText(activity, activity.getString(R.string.toast_song_deleted), Toast.LENGTH_SHORT).show()
            onDeleted?.invoke(deletedSongs)
        }
        return true
    }

    private fun finalizeSongDeletion(context: Context, deletedSongs: List<Music>) {
        if (deletedSongs.isEmpty()) return

        val deletedIds = deletedSongs.map { it.id }.toSet()

        MusicService.allSongs = ArrayList(MusicService.allSongs.filter { it.id !in deletedIds })
        if (MusicService.playlist.isNotEmpty()) {
            MusicService.playlist = ArrayList(MusicService.playlist.filter { it.id !in deletedIds })
        }

        FavouriteManager.init(context.applicationContext)
        for (song in deletedSongs) {
            FavouriteManager.removeFavourite(song)
        }

        needsMusicReload = true

        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            val db = MusicDatabase.getDatabase(appCtx)
            val favDao = db.FavouriteDao()
            val playlistSongDao = db.PlaylistSongDao()
            for (song in deletedSongs) {
                try {
                    favDao.removeFavourite(FavouriteEntity(song.id))
                    playlistSongDao.removeSongFromAllPlaylists(song.id)
                } catch (_: Exception) {
                }
            }
        }
    }
}
