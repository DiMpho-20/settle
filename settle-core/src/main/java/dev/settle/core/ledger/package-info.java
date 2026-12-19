/**
 * Double-entry ledger: accounts, journal entries, postings and balances.
 *
 * <p>The ledger knows nothing about payments. Other modules record financial movements through
 * {@link dev.settle.core.ledger.Ledger} and reference their own records in an entry's reference.
 * Amounts are signed minor units: debit positive, credit negative. See docs/design/ledger-schema.md.
 */
package dev.settle.core.ledger;
