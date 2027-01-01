package com.awd.teledrive.gallery

import android.content.Context
import android.graphics.Bitmap
import com.awd.teledrive.core.utils.ChannelLogoHelper
import java.io.File

/**
 * Delegates to [ChannelLogoHelper] for newly created Gallery backup channels so Gallery and
 * Drive channel folders share the exact same 512x512 white-background TeleEndless logo and
 * fail-safe retry policy.
 */
object GalleryChannelLogoHelper {
    const val LOGO_SIZE_PX = ChannelLogoHelper.LOGO_SIZE_PX
    const val LOGO_JPEG_QUALITY = ChannelLogoHelper.LOGO_JPEG_QUALITY
    const val CACHE_FILE_NAME = ChannelLogoHelper.CACHE_FILE_NAME

    suspend fun applyDefaultLogoForNewChannel(
        isNewlyCreated: Boolean,
        chatId: Long,
        prepareFile: suspend () -> File?,
        setPhoto: suspend (Long, File) -> Boolean,
        onWarn: (String) -> Unit
    ): Boolean = ChannelLogoHelper.applyDefaultLogoForNewChannel(
        isNewlyCreated = isNewlyCreated,
        chatId = chatId,
        hasExistingPhoto = false,
        prepareFile = prepareFile,
        setPhoto = setPhoto,
        onWarn = onWarn
    )

    suspend fun prepareDefaultLogoJpeg(context: Context): File? =
        ChannelLogoHelper.prepareDefaultLogoJpeg(context)

    fun renderBitmapToWhiteJpeg(
        source: Bitmap,
        outFile: File,
        sizePx: Int = LOGO_SIZE_PX,
        quality: Int = LOGO_JPEG_QUALITY
    ): Boolean = ChannelLogoHelper.renderBitmapToWhiteJpeg(source, outFile, sizePx, quality)
}
