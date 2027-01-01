----------------------------- MODULE ApplePin ------------------------------
EXTENDS Integers
VARIABLES today, selectedDay, endDay, days, index, original
vars == <<today, selectedDay, endDay, days, index, original>>
NoDay == 0
NoIndex == -1
StartDay == endDay + 1 - days
Init == /\ today = 100 /\ selectedDay = today /\ endDay = selectedDay
        /\ days = 21 /\ index = NoIndex /\ original = NoDay

\* The chart is unavailable while there is no bundle for selectedDay.
Pin == /\ endDay # NoDay /\ index' \in {0, days - 4, days - 1}
       /\ original' = StartDay + index' /\ UNCHANGED <<today, selectedDay, endDay, days>>
Clear == /\ index # NoIndex /\ index' = NoIndex /\ original' = NoDay
         /\ UNCHANGED <<today, selectedDay, endDay, days>>
Window == /\ days' = (IF days = 21 THEN 90 ELSE 21) /\ index' = NoIndex /\ original' = NoDay
          /\ UNCHANGED <<today, selectedDay, endDay>>
Select(day) == /\ selectedDay' = day /\ day # selectedDay /\ endDay' = NoDay
               /\ UNCHANGED <<days, index, original>>
Step == /\ UNCHANGED today
        /\ \E delta \in {-1, 1}: /\ selectedDay + delta \in 98..today /\ Select(selectedDay + delta)
ResetToday == /\ UNCHANGED today /\ Select(today)
FollowToday == /\ today' \in (99..101) \ {today}
               /\ IF selectedDay = today \/ selectedDay > today' THEN Select(today')
                  ELSE UNCHANGED <<selectedDay, endDay, days, index, original>>
Publish == /\ endDay = NoDay /\ endDay' = selectedDay
           /\ UNCHANGED <<today, selectedDay, days, index, original>>
Next == Pin \/ Clear \/ Window \/ Step \/ ResetToday \/ FollowToday \/ Publish
WithinWindow == index = NoIndex \/ index \in 0..(days - 1)
SelectionBound == selectedDay <= today /\ (endDay = NoDay \/ endDay = selectedDay)
ClearedOnSwitch == [][(days # days') => index' = NoIndex]_vars
\* TrendsScreen clears the index only on a size change. A new end day can
\* silently rebind a still-valid index to a different calendar date.
SameDate == (index # NoIndex /\ endDay # NoDay) => StartDay + index = original
=============================================================================
