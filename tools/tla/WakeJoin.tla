----------------------------- MODULE WakeJoin -----------------------------
EXTENDS Integers, FiniteSets
\* UTC June day index, civil minutes. Capture offset is in minutes here.
VARIABLES minute, offset, alcohol, ghost, journal, scores, readout, plot, sleep
vars == <<minute,offset,alcohol,ghost,journal,scores,readout,plot,sleep>>
inputs == <<minute,offset,alcohol>>
A == 1
B == 2
C == 3
Civil(i) == CASE i=A -> 11 [] i=B -> 12 [] i=C -> 8
Minute(i) == CASE i=A -> 1410 [] i=B -> minute [] i=C -> 30
Epoch(i) == 1440*Civil(i)+Minute(i)-(IF i=B THEN offset ELSE 0)
Today(i) == (Epoch(i)-240) \div 1440
Shift(i) == IF Minute(i)<300 THEN 0 ELSE 1
Wake(i) == Civil(i)+Shift(i)
Dist(i,j) == LET x == Minute(i)-Minute(j)
                 y == IF x < 0 THEN -x ELSE x
             IN IF y <= 720 THEN y ELSE 1440-y
\* Equal known 100 mg acute caffeine; all times here are morning or evening.
Matches(i,j) == /\ Civil(i)-Civil(j) \in 1..180
                /\ (Dist(i,j)<=90 \/ (Minute(i)<720)=(Minute(j)<720))
Dates == 3..13
Base == [d \in Dates |-> CASE d=4 -> 38 [] d=5 -> 40 [] d=6 -> 42 [] d=7 -> 44
                             [] d=8 -> 46 [] d=9 -> 48 [] d=11 -> 50 [] OTHER -> -1]
None == [id |-> 0, key |-> 0, today |-> 0, wake |-> 0, rows |-> Base, arm |-> {}, matched |-> FALSE]
Point(day,source,v) == [key |-> day, source |-> source, ms |-> v]
Init == /\ minute \in {0,30,60,61,239,240,299,300}
        /\ offset \in (IF minute=30 THEN {0,60} ELSE {0})
        /\ alcohol \in {9,10} /\ ghost=0 /\ journal={C} /\ scores=Base
        /\ readout=None /\ plot=[ready |-> FALSE, yes |-> {}, no |-> {}, visible |-> FALSE]
        /\ sleep=[ready |-> FALSE, before |-> {}, during |-> {}]
Preview == /\ ghost=0 /\ ghost'=110 /\ UNCHANGED <<inputs,journal,scores,readout,plot,sleep>>
Commit(i) == /\ i \notin journal /\ journal'=journal \cup {i}
             /\ UNCHANGED <<inputs,ghost,scores,readout,plot,sleep>>
\* One external pass supplies two dated HRVs. Not caused by Dose Detail.
Publish == /\ scores[12] = -1 /\ scores'=[scores EXCEPT ![12]=62, ![13]=72]
           /\ UNCHANGED <<inputs,ghost,journal,readout,plot,sleep>>
Context == /\ ~sleep.ready
           /\ sleep'=[ready |-> TRUE, before |-> {i \in journal : Epoch(i)<=1440*12+60},
                       during |-> {i \in journal : Epoch(i)>1440*12+60 /\ Epoch(i)<=1440*12+480}]
           /\ UNCHANGED <<inputs,ghost,journal,scores,readout,plot>>
Lookup(i) == /\ readout.id=0 /\ i \in journal
             /\ readout'=[None EXCEPT !.id=i, !.key=Civil(i), !.today=Today(i), !.wake=Wake(i)]
             /\ UNCHANGED <<inputs,ghost,journal,scores,plot,sleep>>
\* The loader reads summaries BEFORE its history-doses query, not one immutable bundle.
Summaries == /\ readout.id # 0 /\ readout.arm={} /\ readout.key # 0
             /\ readout'=[readout EXCEPT !.rows=scores, !.arm={readout.id}]
             /\ UNCHANGED <<inputs,ghost,journal,scores,plot,sleep>>
WithArm == /\ readout.arm # {} /\ ~readout.matched
           /\ LET i == readout.id
                  candidates == {j \in journal : Matches(i,j) /\
                                    (readout.rows[Civil(j)]>0 \/ readout.rows[Civil(j)+Shift(i)]>0)}
              IN readout'=[readout EXCEPT !.arm=@ \cup candidates, !.matched=TRUE]
           /\ UNCHANGED <<inputs,ghost,journal,scores,plot,sleep>>
Without == /\ readout.matched /\ ~plot.ready
           /\ LET i == readout.id
                  k == Shift(i)
                  forbidden == {Civil(j): j \in journal} \cup (IF alcohol>=10 THEN {4} ELSE {})
                  clean == {d \in 3..(Civil(i)-1) : d \notin forbidden /\ scores[d+k]>0}
                  yes == {Point(Civil(j),Civil(j)+k,readout.rows[Civil(j)+k]):
                          j \in {p \in readout.arm : readout.rows[Civil(p)+k]>0}}
                  no == {Point(d,d+k,scores[d+k]): d \in clean}
              IN plot'=[ready |-> TRUE, yes |-> yes, no |-> no,
                        visible |-> Cardinality(yes)>=2 /\ Cardinality(no)>=2]
           /\ UNCHANGED <<inputs,ghost,journal,scores,readout,sleep>>
Next == Preview \/ Publish \/ Context \/ Summaries \/ WithArm \/ Without
        \/ (\E i \in {A,B}: Commit(i) \/ Lookup(i))
Spec == Init /\ [][Next]_vars
Safe == /\ journal \subseteq {A,B,C} /\ sleep.before \cup sleep.during \subseteq journal
        /\ sleep.before \cap sleep.during = {}
        /\ (readout.id # 0 => readout.id \in journal /\ readout.wake=IF readout.id=A THEN 12
                                                ELSE IF minute<300 THEN 12 ELSE 13)
        /\ (readout.id=B => readout.today=(IF minute-offset<240 THEN 11 ELSE 12))
        /\ (plot.ready =>
             /\ (\A p \in plot.yes : p.ms>0 /\ p.ms=readout.rows[p.source]
                 /\ (p.key=readout.key => p.source=readout.wake))
             /\ (\A p \in plot.no : p.ms>0 /\ p.ms=scores[p.source] /\ (p.key=4 => alcohol<10))
             /\ {p.key:p \in plot.yes} \cap {p.key:p \in plot.no} = {})
EachOwnWake == ~(plot.visible /\ readout.id=B /\ minute=30 /\ offset=0 /\
                  (\E p \in plot.yes: p.key=11 /\ p.ms # scores[Wake(A)]))
OwnWakeWhenBoth == readout.rows[12] # 62 \/ EachOwnWake
EveryPlotDate == ~plot.visible \/ (\A p \in plot.yes: p.ms=scores[p.key])
FreshTarget == ~(plot.ready /\ readout.id=A /\ scores[12]=62 /\ readout.rows[12]=-1)
NoDuring == ~(B \in sleep.during /\ readout.id=B /\ readout.wake=12 /\ readout.today=12 /\ minute=240)
NoPreviewSplit == ~(ghost=110 /\ journal={A,B,C} /\ minute=300 /\ readout.id=B /\ readout.wake=13
                     /\ A \in sleep.before /\ B \in sleep.during /\ plot.visible)
=============================================================================
