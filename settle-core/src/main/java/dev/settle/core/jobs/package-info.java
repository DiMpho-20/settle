/**
 * Runs the background jobs so that none can hold up another, and shows when one takes too long.
 * It knows the jobs by name only: a job names its scheduler in {@code @Scheduled}. See ADR-0013.
 */
package dev.settle.core.jobs;
