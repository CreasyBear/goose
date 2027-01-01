package com.noop.ui.today

import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import java.io.File

/** The golden days of `spec/golden-snapshots`, for the tests of Today. [TodayGolden] reads one as the page does. */
internal object TodayTestDay {
    fun root(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    fun golden(id: String): GoldenSnapshot = GoldenSnapshotContract.decode(File(root(), "spec/golden-snapshots/$id.json").readText())
}
