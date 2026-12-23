/**
 * Reconciliation: compares each bank's own statement of a settled cycle with Settle's payments,
 * records why every line and payment matched or did not, and queues what did not for a person.
 * It reads payments and settlement cycles and changes neither; it never writes to the ledger.
 */
package dev.settle.core.reconciliation;
