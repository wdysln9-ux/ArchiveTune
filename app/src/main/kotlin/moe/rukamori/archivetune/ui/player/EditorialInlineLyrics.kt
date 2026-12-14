/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import moe.rukamori.archivetune.LocalDatabase
import moe.rukamori.archivetune.LocalPlayerConnection
import moe.rukamori.archivetune.db.entities.needsRemoteFetch
import moe.rukamori.archivetune.di.LyricsHelperEntryPoint
import moe.rukamori.archivetune.models.MediaMetadata
import moe.rukamori.archivetune.ui.component.LyricsEnhanced
import moe.rukamori.archivetune.viewmodels.LyricsRenderScreenState
import moe.rukamori.archivetune.viewmodels.LyricsRenderViewModel

@Composable
internal fun EditorialInlineLyrics(
    mediaMetadata: MediaMetadata,
    durationMs: Long,
    sliderPosition: Long?,
    lyricsSyncOffset: Int,
    textColor: Color,
    modifier: Modifier = Modifier,
    focusAnchorFraction: Float = 0.45f,
) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val context = LocalContext.current
    val database = LocalDatabase.current
    val currentLyrics by playerConnection.currentLyrics.collectAsStateWithLifecycle(initialValue = null)
    val lyricsRenderViewModel: LyricsRenderViewModel = hiltViewModel()
    val lyricsState by lyricsRenderViewModel.state.collectAsStateWithLifecycle()
    val lyricsHelper = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            LyricsHelperEntryPoint::class.java,
        ).lyricsHelper()
    }

    LaunchedEffect(mediaMetadata.id, durationMs) {
        lyricsRenderViewModel.bind(mediaMetadata.id, durationMs)
    }

    LaunchedEffect(mediaMetadata.id, currentLyrics?.lyrics) {
        if (mediaMetadata.isPodcast || !currentLyrics.needsRemoteFetch()) return@LaunchedEffect
        try {
            val existingLyrics = withContext(Dispatchers.IO) {
                database.lyrics(mediaMetadata.id).first()
            }
            if (!existingLyrics.needsRemoteFetch()) return@LaunchedEffect

            val fetched = withContext(Dispatchers.IO) {
                lyricsHelper.getLyrics(mediaMetadata)
            }
            if (!fetched.isConclusive) return@LaunchedEffect

            withContext(Dispatchers.IO) {
                database.query {
                    saveFetchedLyrics(
                        id = mediaMetadata.id,
                        lyrics = fetched.lyrics,
                        provider = fetched.providerName,
                        providerUrl = fetched.providerUrl,
                        providerAuthor = fetched.author,
                        providerAuthorUrl = fetched.authorUrl,
                    )
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when (val state = lyricsState) {
            LyricsRenderScreenState.Loading -> {
                Text(
                    text = "Mencari lirik…",
                    color = textColor.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            is LyricsRenderScreenState.Success -> {
                LyricsEnhanced(
                    lyricsState = state,
                    sliderPositionProvider = { sliderPosition },
                    lyricsSyncOffset = lyricsSyncOffset,
                    modifier = Modifier.fillMaxSize(),
                    textColorOverride = textColor,
                    lyricsLineBlurOverride = false,
                    lyricsRenderViewModel = lyricsRenderViewModel,
                    focusAnchorFraction = focusAnchorFraction,
                )
            }
            LyricsRenderScreenState.Empty,
            is LyricsRenderScreenState.Error -> {
                Text(
                    text = "Lirik tidak tersedia",
                    color = textColor.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}
