package app.kova

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import app.kova.core.CompressionException
import java.util.concurrent.ConcurrentHashMap

/**
 * Android's pickers hand over a copy with the place blanked and the name replaced by a number. When the user allows
 * it, Kova opens the same photo or video in the gallery instead, where nothing is taken out.
 */
class Originals(private val context: Context) {
    private val blanked = ConcurrentHashMap.newKeySet<String>()

    val permissions: Array<String> = (if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)).plus(Manifest.permission.ACCESS_MEDIA_LOCATION).toTypedArray()

    private fun has(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    val allowed get() = permissions.all(::has)

    fun isPhoto(source: String) = context.contentResolver.getType(Uri.parse(source))?.startsWith("image/") == true

    /** The gallery entry behind a picked address, when it is stored on this device and belongs to this user. */
    fun entry(source: String): Uri? {
        val uri = Uri.parse(source)
        val path = uri.pathSegments
        val id = when {
            // Another profile's address starts with its number, as in content://10@media/.
            uri.userInfo != null && uri.userInfo != user -> null
            uri.host == "com.android.providers.media.documents" -> uri.lastPathSegment?.takeIf { it.startsWith("image:") || it.startsWith("video:") }?.substringAfter(':')
            uri.host != "media" -> null
            // content://media/picker/<user>/<provider>/media/<id>. Other providers are cloud libraries.
            path.firstOrNull()?.startsWith("picker") == true ->
                uri.lastPathSegment.takeIf { path.any { it.startsWith("com.android.providers.media") || it.startsWith("com.google.android.providers.media") } && user in path }
            else -> uri.lastPathSegment
        }?.toLongOrNull() ?: return null
        return ContentUris.withAppendedId(if (isPhoto(source)) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
    }

    fun open(source: String): ParcelFileDescriptor {
        val resolver = context.contentResolver
        val entry = entry(source)
        if (entry != null && has(Manifest.permission.ACCESS_MEDIA_LOCATION)) try {
            resolver.openFileDescriptor(MediaStore.setRequireOriginal(entry), "r")?.let { blanked -= source; return it }
        } catch (e: Exception) { /* Not among the files the user allowed, so the picked copy has to do. */ }
        if (Uri.parse(source).host == "media" || entry != null) blanked += source
        return resolver.openFileDescriptor(Uri.parse(source), "r") ?: throw CompressionException("Can't open this file")
    }

    /** True when the file last opened for [source] may have had its place taken out by Android. */
    fun mayBeBlanked(source: String) = source in blanked
    fun forget(source: String) { blanked -= source }

    private val user = (Process.myUid() / 100_000).toString()
}
