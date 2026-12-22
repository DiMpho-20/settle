/**
 * The transactional outbox: messages to send, stored in the transaction that requires them, and
 * claimed by relays with {@code FOR UPDATE SKIP LOCKED}. It knows when to try and when to give up,
 * not what a message means or how to send it.
 */
package dev.settle.core.outbox;
