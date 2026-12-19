/**
 * Interbank messages exchanged between Settle and simulated participant banks.
 *
 * <p>The shapes are inspired by a small subset of ISO 20022 (pacs.008 credit transfer, pacs.002
 * status report). They are JSON, not ISO 20022 XML, and make no claim of compliance. Amounts are
 * decimal strings in major units so no JSON parser converts them through floating point.
 */
package dev.settle.messages;
