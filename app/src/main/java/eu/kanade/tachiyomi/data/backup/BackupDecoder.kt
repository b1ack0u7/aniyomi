package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import okio.gzip
import okio.source
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.io.InputStream

class BackupDecoder(
    private val context: Context,
    private val parser: ProtoBuf = Injekt.get(),
) {
    fun decodeMetadata(uri: Uri): BackupSummary = openReader(uri).use { it.readSummary() }

    /** Opens raw or gzipped protobuf; the caller owns the returned reader. */
    fun openReader(
        uri: Uri,
        legacy: Boolean = false,
        collectMetadata: Boolean = true,
        reviewable: Boolean = false,
    ): BackupReader {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open backup")
        if (!reviewable) return openReader(input, legacy, collectMetadata)
        val bounded = input.source().limitBackupBytes(MAX_REVIEW_FILE_BYTES).buffer().inputStream()
        return openReader(bounded, legacy, collectMetadata, MAX_REVIEW_DECODED_BYTES)
    }

    internal fun openReader(
        input: InputStream,
        legacy: Boolean,
        collectMetadata: Boolean,
        maxDecodedBytes: Long? = null,
        collectExtensions: Boolean = true,
    ): BackupReader {
        var source: BufferedSource = input.source().buffer()
        try {
            if (source.request(2) && source.peek().readShort().toInt() == GZIP_SIGNATURE) {
                source = source.gzip().buffer()
            }
            if (maxDecodedBytes != null) source = source.limitBackupBytes(maxDecodedBytes).buffer()
            source.require(1)
            if (source.request(2) && source.peek().readShort().toInt() in JSON_SIGNATURES) {
                throw IOException(context.stringResource(MR.strings.invalid_backup_file_json))
            }
            return BackupReader(source, parser, legacy, collectMetadata, collectExtensions)
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }

    companion object {
        private const val GZIP_SIGNATURE = 0x1f8b
        private val JSON_SIGNATURES = setOf(0x7b7d, 0x7b22, 0x7b0a)
    }
}

internal const val MAX_REVIEW_FILE_BYTES = 64L * 1024 * 1024
internal const val MAX_REVIEW_DECODED_BYTES = 96L * 1024 * 1024

internal fun Source.limitBackupBytes(limit: Long): Source = object : ForwardingSource(this) {
    private var remaining = limit

    override fun read(sink: Buffer, byteCount: Long): Long {
        val count = super.read(sink, minOf(byteCount, remaining + 1))
        if (count > remaining) throw IOException("Backup exceeds the review size limit")
        if (count > 0) remaining -= count
        return count
    }
}
