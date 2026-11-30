package io.rustterm.terminal

/** Pure first-launch gate, kept independent of Android so it can be tested on the JVM. */
object FirstRunStorageFlow {
    fun shouldOffer(freshLinuxSetup: Boolean, alreadyGranted: Boolean, choiceRecorded: Boolean): Boolean =
        freshLinuxSetup && !alreadyGranted && !choiceRecorded
}
