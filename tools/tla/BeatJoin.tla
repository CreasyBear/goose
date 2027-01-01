----------------------------- MODULE BeatJoin -----------------------------
EXTENDS Integers, FiniteSets
\* D=12. One common key (owner,t0,800,0), plus disjoint alternating tails.
\* 0 = no source/reading not attempted; -1 = absent value. Clock is first writer.
VARIABLES size, prior, std, hist, first, label, input, rev, pass, db, date, io, screen
vars == <<size, prior, std, hist, first, label, input, rev, pass, db, date, io, screen>>
radio == <<std,hist,first,label,input>>
ui == <<date,io,screen>>
fixed == <<size,prior>>
Ages == {8,9,10,11,12,13}
History == {d \in Ages : d >= 12-prior}
Fold == {d \in History : d < 12}
\* Equal 40 ms/60 bpm priors, RHR=60, Rest=85, v1 outputs rounded to %.
Charge(h,n) == IF n < 4 \/ h = -1 THEN -1 ELSE IF h = 40 THEN 58 ELSE 91
Row(d,v,h,n) == [day |-> d, version |-> v, ms |-> h, pct |-> Charge(h,n)]
Idle == [step |-> "ready", probe |-> 0, cut |-> 0, path |-> 0, beats |-> 0,
         ms |-> -1, n |-> 0, pct |-> -1]
Empty == Row(0,0,-1,0)
Fresh == [step |-> "idle", day |-> 0, key |-> 0, row |-> Empty, atApply |-> 0]
Init == /\ size \in {19,20} /\ prior \in {3,4}
        /\ std = 0 /\ hist = 0 /\ first = 0 /\ label = 0 /\ input = 0 /\ rev = 0
        /\ pass = Idle /\ db = Row(12,1,40,prior)
        /\ date = 12 /\ io = Fresh /\ screen = Empty
\* Standard ends at 2 (suppressed). History: 2 inserted, 3 notified, 4 promoted, 5 notified.
Standard == /\ std = 0 /\ std' = 1
            /\ UNCHANGED <<fixed,hist,first,label,input,rev,pass,db,ui>>
HistoryBatch == /\ hist = 0 /\ hist' = 1
                /\ UNCHANGED <<fixed,std,first,label,input,rev,pass,db,ui>>
Insert(ch) == /\ IF ch = 7 THEN std = 1 ELSE hist = 1
              /\ std' = IF ch = 7 THEN 2 ELSE std
              /\ hist' = IF ch = 5 THEN 2 ELSE hist
              /\ first' = IF first = 0 THEN ch ELSE first
              /\ label' = IF label = 0 THEN ch ELSE label
              /\ input' = input+1 /\ UNCHANGED <<fixed,rev,pass,db,ui>>
Promote == /\ hist = 3 /\ label = 7 /\ hist' = 4 /\ label' = 5
           /\ input' = input+1 /\ UNCHANGED <<fixed,std,first,rev,pass,db,ui>>
Notify == /\ hist \in {2,4} /\ hist' = hist+1
          /\ rev' = rev+1 /\ UNCHANGED <<fixed,std,first,label,input,pass,db,ui>>
Probe == /\ pass.step = "ready" /\ pass' = [pass EXCEPT !.step="probe", !.probe=input]
         /\ UNCHANGED <<fixed,radio,rev,db,ui>>
S == IF std < 2 THEN 0 ELSE IF label = 7 THEN 26 ELSE 25
H == IF hist < 2 THEN 0 ELSE IF label = 5 THEN size ELSE size-1
Winner == IF H+S = 0 THEN 0 ELSE IF 5*H >= 4*S THEN 5 ELSE 7
ReadRR == /\ pass.step = "probe"
          /\ pass' = [pass EXCEPT !.step="train", !.cut=input, !.path=Winner,
                         !.beats=IF Winner=5 THEN H ELSE S]
          /\ UNCHANGED <<fixed,radio,rev,db,ui>>
\* Main wake session ends on D, no other eligible bins. Bad wear rejects the block.
Night(worn) == /\ pass.step = "train"
               /\ pass' = [pass EXCEPT !.step="night",
                     !.ms=IF ~worn \/ pass.beats < 20 THEN -1 ELSE IF pass.path=5 THEN 60 ELSE 40]
               /\ UNCHANGED <<fixed,radio,rev,db,ui>>
Score == /\ pass.step = "night"
         /\ pass' = [pass EXCEPT !.step="score", !.n=Cardinality(Fold),
                      !.pct=Charge(pass.ms,Cardinality(Fold))]
         /\ UNCHANGED <<fixed,radio,rev,db,ui>>
Persist == /\ pass.step = "score" /\ pass' = [pass EXCEPT !.step="committed"]
           /\ db' = [day |-> 12, version |-> 2, ms |-> pass.ms, pct |-> pass.pct]
           /\ UNCHANGED <<fixed,radio,rev,ui>>
Fail == /\ pass.step = "score" /\ pass' = [pass EXCEPT !.step="failed"]
        /\ UNCHANGED <<fixed,radio,rev,db,ui>>
Return == /\ pass.step = "committed" /\ pass' = [pass EXCEPT !.step="returned"]
          /\ rev' = rev+1 /\ UNCHANGED <<fixed,radio,db,ui>>
Launch == /\ io.step = "idle" /\ io' = [Fresh EXCEPT !.step="started", !.key=rev, !.day=date]
          /\ UNCHANGED <<fixed,radio,rev,pass,db,date,screen>>
ReadDay == /\ io.step = "started" /\ io' = [io EXCEPT !.step="sampled",
                !.row=IF io.day = 12 THEN db ELSE Row(13,1,48,0)]
           /\ UNCHANGED <<fixed,radio,rev,pass,db,date,screen>>
Complete == /\ io.step = "sampled" /\ io.key = rev
            /\ screen' = io.row /\ io' = [io EXCEPT !.step="shown", !.atApply=db.version]
            /\ UNCHANGED <<fixed,radio,rev,pass,db,date>>
Discard == /\ io.step \in {"started","sampled"} /\ io.key # rev /\ io' = Fresh
           /\ UNCHANGED <<fixed,radio,rev,pass,db,date,screen>>
Switch == /\ date = 12 /\ date' = 13 /\ io' = Fresh /\ screen' = Empty
          /\ UNCHANGED <<fixed,radio,rev,pass,db>>
Next == Standard \/ HistoryBatch \/ (\E ch \in {5,7}: Insert(ch)) \/ Notify \/ Promote
        \/ Probe \/ ReadRR \/ (\E b \in BOOLEAN: Night(b)) \/ Score \/ Persist \/ Fail \/ Return
        \/ Launch \/ ReadDay \/ Complete \/ Discard \/ Switch
Spec == Init /\ [][Next]_vars
Safe == /\ (first=5 => label=5) /\ (hist=5 => first=7 /\ label=5)
        /\ (db.version=2 => db.ms=pass.ms /\ pass.n=prior /\ pass.cut>=pass.probe
            /\ (db.ms=60 => pass.path=5 /\ pass.beats>=20)
            /\ (db.ms=40 => pass.path=7 /\ pass.beats>=20)
            /\ (db.pct # -1 <=> db.ms # -1 /\ prior=4))
        /\ (screen # Empty => screen.day=date /\ screen=io.row)
        /\ (screen.version=2 => screen=db /\ (screen.pct=91 => pass.path=5 /\ size=20 /\ prior=4))
\* Strong hypotheses, not implementation fences.
NoMissedPromotion == ~(pass.step="returned" /\ hist=5 /\ size=20 /\ db.ms=40 /\ pass.cut=2 /\ db.pct=58 /\ pass.probe=1)
CurrentCompletion == ~(io.step="shown" /\ io.key=rev /\ hist=5 /\ pass.cut=3 /\ date=12 /\ db.ms=60 /\ screen.ms=40 /\ io.atApply=2
                        /\ screen.pct=58 /\ screen.version<db.version)
NoHeldOld == ~(pass.step="returned" /\ hist=5 /\ pass.cut=3 /\ date=12 /\ screen.pct=58 /\ db.pct=91 /\ io.atApply=1)
NoEndToEnd == ~(first=7 /\ hist=5 /\ pass.step="returned" /\ screen.pct=91 /\ io.key=rev)
=============================================================================
