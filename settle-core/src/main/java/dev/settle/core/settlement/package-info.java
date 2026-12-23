/**
 * Settlement: cycles between cut-offs, what the home institution owes each bank for a cycle, and
 * the one ledger entry that pays it. It posts only through the ledger's public interface and moves
 * payments only through {@link dev.settle.core.payments.PaymentsInCycle}.
 */
package dev.settle.core.settlement;
