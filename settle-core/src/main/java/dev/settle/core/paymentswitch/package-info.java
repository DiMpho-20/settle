/**
 * The payment switch: routes instructions to participant banks and records delivery attempts.
 * It never writes ledger entries or changes payment state; the payments module does that based
 * on what the switch reports.
 */
package dev.settle.core.paymentswitch;
