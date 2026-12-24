package app.remotely.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import app.remotely.data.archive.HlsArchive
import kotlinx.coroutines.runBlocking

/** Gives the player the playlists of an [HlsArchive]; the segments they name come from the network. */
@UnstableApi
class ArchiveDataSource private constructor(private val archive: HlsArchive, private val network: DataSource) : DataSource {
    private var current: DataSource = network

    /** Called on the player's loading thread, so waiting for the server here is what is expected. */
    override fun open(dataSpec: DataSpec): Long {
        current = if (dataSpec.uri.scheme == SCHEME) {
            val name = dataSpec.uri.lastPathSegment.orEmpty()
            ByteArrayDataSource(runBlocking { archive.playlist(name) }.toByteArray())
        } else {
            network
        }
        return current.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = current.read(buffer, offset, length)
    override fun getUri(): Uri? = current.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current.responseHeaders
    override fun addTransferListener(transferListener: TransferListener) = network.addTransferListener(transferListener)
    override fun close() = current.close()

    class Factory(private val archive: HlsArchive, private val network: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = ArchiveDataSource(archive, network.createDataSource())
    }

    companion object {
        private const val SCHEME = "archive"
        fun uri(name: String): Uri = Uri.parse("$SCHEME://programme/$name")
    }
}
