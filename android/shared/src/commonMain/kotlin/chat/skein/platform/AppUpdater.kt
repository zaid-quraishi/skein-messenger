package chat.skein.platform

/**
 * Starting an update the way this install was delivered: Play's own flow for a Play install,
 * and the direct download address for everything else. A seam on [Platform] like [DeviceAuth],
 * defaulted to [NoAppUpdater], because the JVM target has neither.
 */
interface AppUpdater {
    /**
     * Whether Play installed this copy: Play then offers its own dialog, and ours stays away.
     */
    val viaPlay: Boolean

    /** Starts the update: Play's flow on a Play install, else opens [downloadUrl]. */
    fun start(downloadUrl: String?)
}

/** No update channel at all: the JVM target, and any platform without one. */
object NoAppUpdater : AppUpdater {
    override val viaPlay: Boolean = false

    override fun start(downloadUrl: String?) = Unit
}
