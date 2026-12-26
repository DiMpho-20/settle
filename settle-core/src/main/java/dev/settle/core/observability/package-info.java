/**
 * Makes behaviour visible: correlation ids in every log line, traces that survive a restart, and
 * metrics about work that is waiting. It only watches. Nothing here decides anything about a
 * payment, and business modules work the same with metrics and tracing switched off.
 */
package dev.settle.core.observability;
