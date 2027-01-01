----------------------------- MODULE AppleRead -----------------------------
EXTENDS Naturals, Sequences
CONSTANT RetargetWrite
VARIABLE s

Modes == {"live", "demo"}
CalendarDay == 2
MaxSerial == 4
None == ""
Empty == <<>>
Request(kind, serial, mode, day) == <<kind, serial, mode, day>>
Present(serial, mode) == Request("present", serial, mode, CalendarDay)
Day(serial, mode, day) == IF day < CalendarDay THEN Request("day", serial, mode, day) ELSE Empty
Jobs(p, d) == {p, d} \ {Empty}

Init ==
    LET p == Present(1, "live") IN
    s = [mode |-> "live", selectedDay |-> CalendarDay, serial |-> 1,
         presentRead |-> p, dayRead |-> Empty, requests |-> {p},
         bundle |-> Empty, dayBundle |-> Empty,
         phase |-> "idle", source |-> None, result |-> "none", ledger |-> Empty]

PresentBundle == IF s.bundle # Empty /\ s.bundle[3] = s.mode THEN s.bundle ELSE Empty
MatchesSelection(b) == b # Empty /\ b[3] = s.mode /\ b[4] = s.selectedDay

\* Refresh replaces both requests; selecting a day cancels only the day read.
\* Outstanding cancelled jobs may still finish, but cannot publish.
RefreshRecord(mode) ==
    LET serial == s.serial + 1
        p == Present(serial, mode)
        d == Day(serial, mode, s.selectedDay)
    IN [s EXCEPT !.mode = mode, !.serial = serial, !.presentRead = p, !.dayRead = d,
                 !.requests = @ \cup Jobs(p, d), !.dayBundle = IF d = Empty THEN Empty ELSE @]

\* Reserve one serial for the refresh issued when a write finishes.
ReadBudget == s.serial < (IF s.phase = "idle" THEN MaxSerial ELSE MaxSerial - 1)
Refresh == /\ ReadBudget /\ \E mode \in Modes: s' = RefreshRecord(mode)
Select ==
    /\ ReadBudget
    /\ \E day \in {1, CalendarDay} \ {s.selectedDay}:
        LET serial == s.serial + 1
            d == Day(serial, s.mode, day)
        IN s' = [s EXCEPT !.serial = serial, !.selectedDay = day, !.dayRead = d,
                          !.requests = @ \cup Jobs(Empty, d), !.dayBundle = IF d = Empty THEN Empty ELSE @]

Complete == \E r \in s.requests:
    LET remaining == [s EXCEPT !.requests = @ \ {r}]
    IN \/ s' = remaining  \* failure or cancellation
       \/ /\ r = s.presentRead
          /\ s' = [remaining EXCEPT !.bundle = r]
       \/ /\ r = s.dayRead /\ MatchesSelection(r)
          /\ s' = [remaining EXCEPT !.dayBundle = r]

CanWrite(source) == source = s.mode /\ PresentBundle # Empty /\ s.phase = "idle" /\ s.serial < MaxSerial
AdmitMeal == /\ s.source = None /\ \E source \in Modes:
                /\ CanWrite(source) /\ s' = [s EXCEPT !.source = source, !.phase = "meal"]
AdmitRetry == /\ s.result = "partial" /\ CanWrite(s.source)
              /\ s' = [s EXCEPT !.phase = "caffeine"]

\* The synchronous gate pins source before scheduling. The control deliberately
\* breaks that pin after suspension, not the read publication rules.
Destination == IF RetargetWrite THEN s.mode ELSE s.source
SaveMeal == /\ s.phase = "meal"
            /\ s' = [s EXCEPT !.phase = "caffeine", !.ledger = Append(@, <<"meal", Destination>>)]
FinishWrite(result, ledger) ==
    [RefreshRecord(s.mode) EXCEPT !.phase = "idle", !.result = result, !.ledger = ledger]
FailMeal == /\ s.phase = "meal" /\ s' = FinishWrite("failed", s.ledger)
SaveCaffeine == /\ s.phase = "caffeine"
                /\ s' = FinishWrite("saved", Append(s.ledger, <<"caffeine", Destination>>))
FailCaffeine == /\ s.phase = "caffeine"
                /\ s' = FinishWrite(IF s.result = "partial" THEN "failed" ELSE "partial", s.ledger)

Next == Refresh \/ Select \/ Complete \/ AdmitMeal \/ AdmitRetry \/ SaveMeal \/ FailMeal \/ SaveCaffeine \/ FailCaffeine
Spec == Init /\ [][Next]_s

LatestPublication == [][
    /\ (s'.bundle # s.bundle => s'.bundle = s.presentRead /\ s'.bundle[3] = s.mode)
    /\ (s'.dayBundle # s.dayBundle /\ s'.dayBundle # Empty => s'.dayBundle = s.dayRead /\ MatchesSelection(s'.dayBundle))
    ]_s
PresentAdmission == [][(s.phase = "idle" /\ s'.phase # "idle") =>
    s'.source = s.mode /\ PresentBundle # Empty]_s
AtMostOneMeal == Len(s.ledger) <= 2 /\ (Len(s.ledger) > 0 => s.ledger[1][1] = "meal")
                 /\ (Len(s.ledger) = 2 => s.ledger[2][1] = "caffeine")
PartialHasMeal == s.result = "partial" => Len(s.ledger) = 1
ReceiptNeedsWrite == s.result = "saved" => Len(s.ledger) = 2
ScreenEqualsDestination == \A i \in 1..Len(s.ledger): s.ledger[i][2] = s.source
=============================================================================
