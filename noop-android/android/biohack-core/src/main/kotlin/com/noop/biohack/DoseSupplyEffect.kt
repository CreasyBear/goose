package com.noop.biohack

/** The counter can debit only the amount available when the dose is saved. */
fun appliedDoseDebit(balance: Double, requested: Double): Double =
    balance - (balance - requested).coerceAtLeast(0.0)
