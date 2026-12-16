/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.viewmodels

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import moe.rukamori.archivetune.ai.AiLyricsSongContext
import moe.rukamori.archivetune.ai.AiLyricsTranslator
import moe.rukamori.archivetune.ai.AiServiceConfig
import moe.rukamori.archivetune.constants.AiApiKeyKey
import moe.rukamori.archivetune.constants.AiCustomEndpointKey
import moe.rukamori.archivetune.constants.AiCustomModelKey
import moe.rukamori.archivetune.constants.AiCustomPromptKey
import moe.rukamori.archivetune.constants.AiProvider
import moe.rukamori.archivetune.constants.AiProviderKey
import moe.rukamori.archivetune.constants.AiRequestParametersKey
import moe.rukamori.archivetune.constants.AiSelectedModelKey
import moe.rukamori.archivetune.constants.AutoTranslateLyricsKey
import moe.rukamori.archivetune.constants.AutoTranslateLyricsMethodKey
import moe.rukamori.archivetune.constants.TranslatorTargetLangKey
import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.db.entities.LyricsEntity
import moe.rukamori.archivetune.extensions.toEnum
import moe.rukamori.archivetune.lyrics.LyricsUtils
import moe.rukamori.archivetune.models.MediaMetadata
import moe.rukamori.archivetune.lyrics.PrepareLyricsUseCase
import moe.rukamori.archivetune.lyrics.translation.TranslateLyricsUseCase
import moe.rukamori.archivetune.utils.dataStore
import moe.rukamori.archivetune.lyrics.PreparedLyrics
import moe.rukamori.archivetune.utils.reportException
import javax.inject.Inject

sealed interface LyricsRenderScreenState {
    data object Loading : LyricsRenderScreenState

    @Immutable
    data class Success(
        val lyrics: PreparedLyrics,
    ) : LyricsRenderScreenState

    data object Empty : LyricsRenderScreenState

    @Immutable
    data class Error(
        val reason: LyricsRenderError,
    ) : LyricsRenderScreenState
}

enum class LyricsRenderError {
    INVALID_LYRICS,
}

@HiltViewModel
class LyricsRenderViewModel
    @Inject
    constructor(
        private val prepareLyrics: PrepareLyricsUseCase,
        private val database: MusicDatabase,
        private val translateLyricsUseCase: TranslateLyricsUseCase,
        @ApplicationContext private val context: Context,
    ) : ViewModel() {
        private val _state = MutableStateFlow<LyricsRenderScreenState>(LyricsRenderScreenState.Loading)
        val state: StateFlow<LyricsRenderScreenState> = _state.asStateFlow()

        private val _playbackPositionMs = MutableStateFlow(0L)
        val playbackPositionMs: StateFlow<Long> = _playbackPositionMs.asStateFlow()
        private val playbackClock = LyricsPlaybackClock()

        private var observationJob: Job? = null
        private var autoTranslationObservationJob: Job? = null
        private var autoTranslationAttemptedMediaId: String? = null
        private var binding: Binding? = null
        private var translationVisibilityJob: Job? = null

        fun onShowTranslationsChanged(show: Boolean) {
            val lyrics = (_state.value as? LyricsRenderScreenState.Success)?.lyrics ?: return
            if (!lyrics.hasTranslations) return
            translationVisibilityJob?.cancel()
            translationVisibilityJob = viewModelScope.launch {
                try {
                    prepareLyrics.setShowTranslations(show)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    reportException(exception)
                    _state.value = LyricsRenderScreenState.Error(LyricsRenderError.INVALID_LYRICS)
                }
            }
        }

        fun onPlaybackPositionChanged(positionMs: Long) {
            _playbackPositionMs.value = playbackClock.reset(positionMs)
        }

        fun onPlaybackFrame(
            positionMs: Long,
            sampleTimeNanos: Long,
            playbackSpeed: Float,
            isAdvancing: Boolean,
            durationMs: Long,
        ) {
            _playbackPositionMs.value =
                playbackClock.update(positionMs, sampleTimeNanos, playbackSpeed, isAdvancing, durationMs)
        }

        fun bind(
            mediaMetadata: MediaMetadata,
            durationMs: Long,
        ) {
            val mediaId = mediaMetadata.id
            val nextBinding = Binding(mediaId, durationMs.coerceAtLeast(0L))
            if (binding == nextBinding) return

            val mediaChanged = binding?.mediaId != mediaId
            binding = nextBinding
            observationJob?.cancel()
            if (mediaChanged) {
                _state.value = LyricsRenderScreenState.Loading
                autoTranslationObservationJob?.cancel()
                autoTranslationAttemptedMediaId = null
                autoTranslationObservationJob =
                    viewModelScope.launch {
                        combine(
                            database.lyrics(mediaId),
                            context.dataStore.data,
                        ) { entity, preferences -> entity to preferences }
                            .collect { (entity, preferences) ->
                                if (autoTranslationAttemptedMediaId == mediaId) return@collect
                                if (preferences[AutoTranslateLyricsKey] != true) return@collect
                                val sourceLyrics =
                                    entity
                                        ?.takeIf { stored ->
                                            stored.lyrics.isNotBlank() &&
                                                stored.lyrics != LyricsEntity.LYRICS_NOT_FOUND &&
                                                !stored.hasTranslationSource()
                                        }?.lyrics
                                        ?: return@collect
                                val targetLanguage =
                                    preferences[TranslatorTargetLangKey]
                                        ?.takeIf(String::isNotBlank)
                                        ?: return@collect

                                autoTranslationAttemptedMediaId = mediaId
                                try {
                                    if (preferences[AutoTranslateLyricsMethodKey] == "AI") {
                                        val aiPreferences = context.dataStore.data.first()
                                        val translatedLyrics =
                                            AiLyricsTranslator().translate(
                                                config =
                                                    AiServiceConfig(
                                                        provider = aiPreferences[AiProviderKey].toEnum(AiProvider.NONE),
                                                        apiKey = aiPreferences[AiApiKeyKey].orEmpty(),
                                                        customEndpoint = aiPreferences[AiCustomEndpointKey].orEmpty(),
                                                        requestParameters = aiPreferences[AiRequestParametersKey].orEmpty(),
                                                        model =
                                                            if (aiPreferences[AiProviderKey].toEnum(AiProvider.NONE) == AiProvider.CUSTOM) {
                                                                aiPreferences[AiCustomModelKey].orEmpty()
                                                            } else {
                                                                aiPreferences[AiSelectedModelKey].orEmpty()
                                                            },
                                                    ),
                                                lyrics = sourceLyrics,
                                                targetLanguage = targetLanguage,
                                                song =
                                                    AiLyricsSongContext(
                                                        title = mediaMetadata.title,
                                                        artist = mediaMetadata.artists.joinToString(", ") { it.name },
                                                    ),
                                                customPrompt = aiPreferences[AiCustomPromptKey].orEmpty(),
                                            )
                                        val usableLyrics =
                                            LyricsUtils.normalizeLyricsText(translatedLyrics)
                                                .takeIf(LyricsUtils::hasMeaningfulLyricsContent)
                                            ?: return@collect
                                        database.query {
                                            replaceLyricsKeepingProvider(
                                                id = mediaId,
                                                lyrics = usableLyrics,
                                                source = LyricsEntity.Source.AI_TRANSLATION.value,
                                            )
                                        }
                                    } else {
                                        translateLyricsUseCase(
                                            mediaId = mediaId,
                                            lyrics = sourceLyrics,
                                            targetLanguage = targetLanguage,
                                        )
                                    }
                                } catch (exception: CancellationException) {
                                    throw exception
                                } catch (exception: Exception) {
                                    reportException(exception)
                                }
                            }
                    }
            }
            observationJob =
                viewModelScope.launch {
                    prepareLyrics.observe(nextBinding.mediaId, nextBinding.durationMs).collect { result ->
                        _state.value =
                            result.fold(
                                onSuccess = { lyrics ->
                                    when {
                                        lyrics == null -> LyricsRenderScreenState.Loading
                                        lyrics.lines.isEmpty() -> LyricsRenderScreenState.Empty
                                        else -> LyricsRenderScreenState.Success(lyrics)
                                    }
                                },
                                onFailure = { throwable ->
                                    if (throwable is CancellationException) throw throwable
                                    reportException(throwable)
                                    LyricsRenderScreenState.Error(LyricsRenderError.INVALID_LYRICS)
                                },
                            )
                    }
                }
        }

        private data class Binding(
            val mediaId: String,
            val durationMs: Long,
        )
    }
