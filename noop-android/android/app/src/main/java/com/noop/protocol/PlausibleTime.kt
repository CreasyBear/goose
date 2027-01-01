package com.noop.protocol

/** The first second that a WHOOP can have recorded (November 2023). A time before it is that of a clock that was wrong (#547). */
const val MIN_PLAUSIBLE_UNIX: Long = 1_700_000_000L

/** How far a recorded time can lie ahead of now, one day. Nothing is recorded before it happens, and a clock can be a little off (#547). */
const val FUTURE_MARGIN: Long = 86_400L
