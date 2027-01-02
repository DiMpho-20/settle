package dev.settle.core.simulation;

/** A named way for a simulated bank to fail. */
public enum Scenario { NORMAL, LOSE_ANSWER, STALL_ANSWER, LOSE_INSTRUCTION, DELIVER_LATE, BANK_DOWN, CRASH_BANK, ANSWER_TWICE, CONTRADICT }
