package org.osservatorionessuno.cadb

import java.io.OutputStream

/**
 * A device shell as the modules use it. A command that cannot run throws [java.io.IOException];
 * a user cancel propagates as [org.osservatorionessuno.qf.AcquisitionCancelledException].
 */
interface ShellExec {
    fun execForEachLine(command: String, onLine: (String) -> Unit)
    fun execToStream(command: String, output: OutputStream)
}
