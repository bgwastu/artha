package net.wastu.artha.core.root

/** Imports require root; saved ledger viewing does not. */
fun interface RootAccess {
    suspend fun verify(): Boolean
}
