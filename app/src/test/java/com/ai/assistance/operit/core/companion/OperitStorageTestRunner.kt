package com.ai.assistance.operit.core.companion

import org.junit.runners.model.FrameworkMethod
import org.robolectric.RobolectricTestRunner
import org.robolectric.internal.bytecode.InstrumentationConfiguration

/** NIO discovers Operit's SFTP provider while Robolectric loads native SQLite resources.
 * Keep SSHD's ServiceLoader interfaces and implementations in the same parent loader.
 * ObjectBox JNI is process-wide: its API and native loader must likewise be shared when
 * isolated application/SDK sandboxes exercise an actual full snapshot restore.
 * The real Markdown/XML JNI entrypoints also share one process-wide library. Keep only
 * their wrappers and immutable boundary values in the parent loader; stream operators
 * and UI state must remain in each sandbox with their coroutine/Compose dependencies. */
class OperitStorageTestRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
    override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration =
        InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method))
            .doNotAcquirePackage("org.apache.sshd.")
            .doNotAcquirePackage("io.objectbox.")
            .doNotAcquireClass("com.ai.assistance.operit.util.streamnative.NativeMarkdownSplitter")
            .doNotAcquireClass("com.ai.assistance.operit.util.streamnative.NativeMarkdownSplitter\$Session")
            .doNotAcquireClass("com.ai.assistance.operit.util.streamnative.NativeMarkdownSplitterKt")
            .doNotAcquireClass("com.ai.assistance.operit.util.streamnative.NativeXmlSplitter")
            .doNotAcquireClass("com.ai.assistance.operit.util.markdown.MarkdownNodeStable")
            .doNotAcquireClass("com.ai.assistance.operit.util.markdown.MarkdownProcessorType")
            .build()
}
