package local.oss.chronicle.features.download

/** A Fetch row may be resumed only when its persisted offset still describes its file. */
object DownloadResumePlanner {
    enum class Decision {
        ACCEPT,
        REJECT_MISSING_DESTINATION,
        REJECT_EMPTY_DESTINATION,
        REJECT_SHORT_DESTINATION,
        REJECT_OFFSET_OUT_OF_RANGE,
        REJECT_TOTAL_MISMATCH,
        REJECT_IDENTITY,
        REJECT_DESTINATION_INVALID,
    }

    data class Result(
        val decision: Decision,
        val resumeOffset: Long,
        val destinationBytes: Long?,
    ) {
        val accepted: Boolean get() = decision == Decision.ACCEPT
    }

    /**
     * [destinationBytes] may exceed [downloadedBytes]: Fetch can persist progress behind the
     * writer. In that case Fetch is allowed to overwrite from its persisted offset, provided the
     * file is not larger than the known resource and the request identity is unchanged.
     */
    fun inspect(
        downloadedBytes: Long,
        fetchTotalBytes: Long,
        expectedBytes: Long?,
        destinationExists: Boolean,
        destinationBytes: Long?,
        requestIdentityMatches: Boolean,
        destinationPlausible: Boolean = true,
    ): Result {
        if (!requestIdentityMatches) return rejected(Decision.REJECT_IDENTITY, destinationBytes)
        if (!destinationPlausible) return rejected(Decision.REJECT_DESTINATION_INVALID, destinationBytes)
        if (downloadedBytes < 0L || fetchTotalBytes < 0L || destinationBytes?.let { it < 0L } == true) {
            return rejected(Decision.REJECT_OFFSET_OUT_OF_RANGE, destinationBytes)
        }
        val expected = expectedBytes?.takeIf { it > 0L }
        if (expected != null && fetchTotalBytes > 0L && fetchTotalBytes != expected) {
            return rejected(Decision.REJECT_TOTAL_MISMATCH, destinationBytes)
        }
        if (expected != null && destinationBytes != null && destinationBytes > expected) {
            return rejected(Decision.REJECT_OFFSET_OUT_OF_RANGE, destinationBytes)
        }
        if (downloadedBytes == 0L) {
            if (!destinationExists) return Result(Decision.ACCEPT, 0L, destinationBytes)
            if (destinationBytes == 0L || destinationBytes == null) {
                return Result(Decision.ACCEPT, 0L, destinationBytes)
            }
            return Result(Decision.ACCEPT, 0L, destinationBytes)
        }
        if (!destinationExists || destinationBytes == null) {
            return rejected(Decision.REJECT_MISSING_DESTINATION, destinationBytes)
        }
        if (destinationBytes == 0L) {
            return rejected(Decision.REJECT_EMPTY_DESTINATION, destinationBytes)
        }
        if (destinationBytes < downloadedBytes) {
            return rejected(Decision.REJECT_SHORT_DESTINATION, destinationBytes)
        }
        return Result(Decision.ACCEPT, downloadedBytes, destinationBytes)
    }

    private fun rejected(decision: Decision, destinationBytes: Long?) =
        Result(decision, resumeOffset = 0L, destinationBytes = destinationBytes)
}
