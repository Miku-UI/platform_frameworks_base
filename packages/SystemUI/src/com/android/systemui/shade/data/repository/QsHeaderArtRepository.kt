/*
 * Copyright (C) 2026 Miku UI
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.shade.data.repository

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import com.android.systemui.common.ui.data.repository.ConfigurationRepository
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.res.R
import com.android.systemui.shade.ShadeDisplayAware
import com.android.systemui.shared.settings.data.repository.SystemSettingsRepository
import com.android.systemui.util.kotlin.emitOnStart
import com.android.systemui.util.settings.SystemSettings
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class QsHeaderArt(
    val customBitmap: Bitmap?,
    val alpha: Float,
    val defaultBitmap: Bitmap? = null,
) {
    companion object {
        val Default = QsHeaderArt(customBitmap = null, alpha = 1f, defaultBitmap = null)
    }
}

@SysUISingleton
class QsHeaderArtRepository
@Inject
constructor(
    @Application private val context: Context,
    @param:ShadeDisplayAware private val shadeResources: Resources,
    @param:ShadeDisplayAware private val configurationRepository: ConfigurationRepository,
    private val systemSettings: SystemSettingsRepository,
    private val systemSettingsProxy: SystemSettings,
    @Background private val backgroundDispatcher: CoroutineDispatcher,
    @Application private val applicationScope: CoroutineScope,
) {
    private val cacheContext = context.createDeviceProtectedStorageContext()
    private val cacheFile = File(cacheContext.filesDir, CACHE_NAME)
    private val cacheRevFile = File(cacheContext.filesDir, CACHE_REV_NAME)

    private val targetSize =
        configurationRepository.onConfigurationChange
            .emitOnStart()
            .map { currentTargetSize() }
            .distinctUntilChanged()

    private val artBitmaps =
        combine(
            systemSettings.intSetting(Settings.System.MIKU_QS_HEADER_CUSTOM, 0),
            systemSettings.intSetting(Settings.System.MIKU_QS_HEADER_REVISION, 0),
            targetSize,
        ) { custom, revision, (maxWidth, maxHeight) ->
            if (custom == 1) {
                val customBmp = loadCustomBitmap(revision, maxWidth, maxHeight)
                if (customBmp != null) {
                    customBmp to null
                } else {
                    null to decodeDefaultBitmap(maxWidth, maxHeight)
                }
            } else {
                clearCache()
                null to decodeDefaultBitmap(maxWidth, maxHeight)
            }
        }

    val art: StateFlow<QsHeaderArt> =
        combine(
                artBitmaps,
                systemSettings.intSetting(Settings.System.MIKU_QS_HEADER_ALPHA, 100),
            ) { (customBmp, defaultBmp), alpha ->
                QsHeaderArt(
                    customBitmap = customBmp,
                    alpha = alpha.coerceIn(0, 100) / 100f,
                    defaultBitmap = defaultBmp,
                )
            }
            .flowOn(backgroundDispatcher)
            .stateIn(applicationScope, SharingStarted.Eagerly, QsHeaderArt.Default)

    private fun currentTargetSize(): Pair<Int, Int> {
        val boundsWidth = shadeResources.configuration.windowConfiguration.bounds.width()
        val maxWidth =
            (if (boundsWidth > 0) boundsWidth else shadeResources.displayMetrics.widthPixels)
                .coerceAtLeast(1)
        val maxHeight =
            (HEADER_HEIGHT_DP * shadeResources.displayMetrics.density)
                .roundToInt()
                .coerceAtLeast(1)
        return maxWidth to maxHeight
    }

    private fun loadCustomBitmap(revision: Int, maxWidth: Int, maxHeight: Int): Bitmap? {
        val cachedRev = cacheRevFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
        if (cachedRev == revision && cacheFile.isFile) {
            return decodeCacheOrNull(maxWidth, maxHeight)
        }
        val path =
            systemSettingsProxy.getStringForUser(
                Settings.System.MIKU_QS_HEADER_PATH,
                UserHandle.USER_CURRENT,
            )
        if (path.isNullOrEmpty()) {
            Log.w(TAG, "Custom QS header enabled but path is empty")
            return null
        }
        val src = File(path)
        if (!src.isFile) {
            Log.w(TAG, "Custom QS header missing at $path")
            return null
        }
        return try {
            src.inputStream().use { input ->
                cacheFile.outputStream().use { output -> input.copyTo(output) }
            }
            cacheRevFile.writeText(revision.toString())
            decodeCacheOrNull(maxWidth, maxHeight)
        } catch (e: IOException) {
            Log.w(TAG, "Failed to load custom QS header image from $path", e)
            null
        } catch (e: SecurityException) {
            Log.w(TAG, "No permission to read custom QS header image at $path", e)
            null
        }
    }

    private fun decodeDefaultBitmap(maxWidth: Int, maxHeight: Int): Bitmap? {
        return try {
            decodeScaled(
                ImageDecoder.createSource(shadeResources, R.drawable.statusbar_miku),
                maxWidth,
                maxHeight,
                cropToFill = false,
            )
        } catch (e: Resources.NotFoundException) {
            Log.w(TAG, "Failed to decode default QS header image", e)
            null
        }
    }

    private fun decodeCacheOrNull(maxWidth: Int, maxHeight: Int): Bitmap? {
        if (!cacheFile.isFile) {
            return null
        }
        return decodeScaled(
            ImageDecoder.createSource(cacheFile),
            maxWidth,
            maxHeight,
            cropToFill = true,
        )
    }

    private fun decodeScaled(
        source: ImageDecoder.Source,
        maxWidth: Int,
        maxHeight: Int,
        cropToFill: Boolean,
    ): Bitmap? {
        return try {
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE)
                val srcW = info.size.width
                val srcH = info.size.height
                if (srcW > 0 && srcH > 0 && maxWidth > 0 && maxHeight > 0) {
                    val scale =
                        if (cropToFill) {
                            minOf(1f, maxOf(maxWidth.toFloat() / srcW, maxHeight.toFloat() / srcH))
                        } else {
                            minOf(1f, maxWidth.toFloat() / srcW, maxHeight.toFloat() / srcH)
                        }
                    if (scale < 1f) {
                        decoder.setTargetSize(
                            (srcW * scale).roundToInt().coerceAtLeast(1),
                            (srcH * scale).roundToInt().coerceAtLeast(1),
                        )
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to decode QS header image", e)
            null
        } catch (e: Resources.NotFoundException) {
            Log.w(TAG, "Failed to decode QS header resource", e)
            null
        }
    }

    private fun clearCache() {
        cacheFile.delete()
        cacheRevFile.delete()
    }

    companion object {
        private const val TAG = "QsHeaderArtRepository"
        private const val CACHE_NAME = "miku_qs_header.jpg"
        private const val CACHE_REV_NAME = "miku_qs_header.rev"
        const val HEADER_HEIGHT_DP = 200
    }
}
