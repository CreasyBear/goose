---------------------------- MODULE OxygenJoin ----------------------------
EXTENDS Integers
CONSTANT Seeded
\* Age relative to D=12. -1 absent; -2 not yet read. One covered HC key.
VARIABLES raw, flag, csv, age, pct, computed, candidate, feed, sleep, monitor, core, job
vars == <<raw,flag,csv,age,pct,computed,candidate,feed,sleep,monitor,core,job>>
env == <<raw,flag,csv,age,pct>>
store == <<computed,candidate,feed>>
Valid(v) == v>=50 /\ v<=100
Exportable(v) == v>=0 /\ v<=100
Value(src,v,a) == [src |-> src, pct |-> v, age |-> a]
Missing == Value("none",-1,-1)
Unread == Value("pending",-2,-1)
Init == /\ raw \in {"absent","offInside","offRejected","old"}
        /\ flag \in BOOLEAN /\ csv \in (IF Seeded THEN {95} ELSE {-1,95})
        /\ age \in {0,7,8} /\ pct \in (IF age=0 THEN {49,50,97,100} ELSE {97})
        /\ computed \in (IF Seeded THEN {0,49,96} ELSE {-1}) /\ candidate=-2
        /\ feed=0 /\ sleep=Unread /\ monitor=Unread /\ core=-2
        /\ job=[step |-> "idle", value |-> -2, sent |-> -1, ledger |-> -1]
\* Normal fresh computation never populates spo2Pct. Byte 82 is 96 when present.
Analyze == /\ candidate=-2 /\ computed'=-1
           /\ candidate'=IF flag /\ raw="offInside" THEN 96 ELSE -1
           /\ UNCHANGED <<env,feed,sleep,monitor,core,job>>
Bucket == /\ feed=0 /\ feed'=1 /\ UNCHANGED <<env,computed,candidate,sleep,monitor,core,job>>
Import == /\ feed=1 /\ feed'=2 /\ UNCHANGED <<env,computed,candidate,sleep,monitor,core,job>>
\* Each reader is one observation, with a separate HC delivery time. No atomic fan-out.
HC == feed=2 /\ Valid(pct) /\ age<=7
Merged == IF csv # -1 THEN csv ELSE computed
Day == /\ core=-2 /\ core'=IF Merged # -1 THEN Merged ELSE IF feed=2 /\ age=0 THEN pct ELSE -1
       /\ UNCHANGED <<env,store,sleep,monitor,job>>
\* Active ID not suffixed: the merged daily is not tagged as calibrated here.
Resolved == IF HC /\ age=0 THEN Value("hc",pct,0)
            ELSE IF Valid(Merged) THEN Value("daily",Merged,0)
            ELSE IF HC THEN Value("hc",pct,age) ELSE Missing
SleepRead == /\ sleep=Unread /\ sleep'=Resolved
             /\ UNCHANGED <<env,store,monitor,core,job>>
\* Monitor chooses the latest vital first. Today's estimate can eclipse older HC.
MonitorRead == /\ monitor=Unread
               /\ monitor'=IF candidate=96 /\ Merged=-1 /\ ~(HC /\ age=0)
                           THEN (IF HC THEN Value("estimateMasksHC",-1,-1) ELSE Missing) ELSE Resolved
               /\ UNCHANGED <<env,store,sleep,core,job>>
Skip == /\ job.step="idle" /\ job'=[job EXCEPT !.step="disabled"]
        /\ UNCHANGED <<env,store,sleep,monitor,core>>
Plan == /\ job.step="idle"
        /\ job'=[job EXCEPT !.step=IF Exportable(computed) THEN "planned" ELSE "empty",
                   !.value=computed]
        /\ UNCHANGED <<env,store,sleep,monitor,core>>
Send == /\ job.step="planned" /\ job'=[job EXCEPT !.step="inserted", !.sent=job.value]
        /\ UNCHANGED <<env,store,sleep,monitor,core>>
Record == /\ job.step="inserted" /\ job'=[job EXCEPT !.step="done", !.ledger=job.sent]
          /\ UNCHANGED <<env,store,sleep,monitor,core>>
Next == Analyze \/ Bucket \/ Import \/ Day \/ SleepRead \/ MonitorRead \/ Skip \/ Plan \/ Send \/ Record
Spec == Init /\ [][Next]_vars
Safe == /\ (candidate=96 => raw="offInside" /\ flag /\ computed=-1)
        /\ (job.sent # -1 => Seeded /\ job.sent=job.value /\ Exportable(job.sent))
        /\ (job.ledger # -1 => job.ledger=job.sent)
        /\ (\A v \in {sleep,monitor} : v.pct>=0 =>
            /\ Valid(v.pct) /\ v.age \in 0..7
            /\ (v.src="hc" => feed=2 /\ v.pct=pct /\ v.age=age)
            /\ (v.src="daily" => v.age=0 /\ (v.pct=csv \/ Seeded)))
        /\ (~Seeded /\ csv=-1 /\ core>=0 => feed=2 /\ age=0 /\ core=pct)
Mirror == ~(raw="absent" /\ csv=-1 /\ sleep.src="hc" /\ sleep.age=0 /\ job.step="empty")
CommonWinner == ~(sleep.src="hc" /\ sleep.age=0 /\ core=95 /\ csv=95 /\ pct=97)
SameCarry == ~(sleep.age=7 /\ monitor.src="estimateMasksHC" /\ candidate=96)
NoLowExport == job.sent=-1 \/ Valid(job.sent)
NoLedgerGap == job.sent=job.ledger
=============================================================================
