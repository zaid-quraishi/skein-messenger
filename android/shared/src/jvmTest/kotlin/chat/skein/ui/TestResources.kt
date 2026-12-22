package chat.skein.ui

import java.io.File

/**
 * `composeResources`, found from the test's working directory.
 *
 * Its own file because two classes read it — [StringEscapesTest] walks every value in it, and
 * [ReportSheetStateTest] reads one line out of it.
 */
internal fun composeResourcesDir(): File {
    var dir: File? = File(System.getProperty("user.dir"))
    repeat(4) {
        val here = dir ?: return@repeat
        File(here, "src/commonMain/composeResources").takeIf { it.isDirectory }?.let { return it }
        File(here, "shared/src/commonMain/composeResources").takeIf { it.isDirectory }?.let { return it }
        dir = here.parentFile
    }
    error("could not find composeResources from ${System.getProperty("user.dir")}")
}
