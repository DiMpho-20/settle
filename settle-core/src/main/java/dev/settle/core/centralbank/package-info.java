/**
 * The central bank, where every bank, Settle included, has an account. It moves the net amounts of a
 * settlement cycle between those accounts, all of them or none, and says so. {@link
 * dev.settle.core.centralbank.SimulatedCentralBank} stands in for a real one: it has books of its own and
 * knows nothing of Settle's payments or ledger.
 */
package dev.settle.core.centralbank;
