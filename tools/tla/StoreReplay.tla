------------------------ MODULE StoreReplay ------------------------
EXTENDS Naturals, FiniteSets
\* One eligible old hour, one owner, one second. 7 = phone/72 bpm; 5 = strap/118 bpm.
\* One equal RR word on each path. first is the immutable time tag, src the mutable label.
VARIABLES word, hot, cold, alt, beat, frozen, pending, phase,
          seen, firstHR, firstRR, complete, flagged
vars == <<word, hot, cold, alt, beat, frozen, pending, phase,
          seen, firstHR, firstRR, complete, flagged>>
Tags == {5,7}
Empty == [first |-> 0, src |-> 0, bad |-> FALSE]
Keep(a,b) == IF a = 0 THEN b ELSE a
Merge(a,b) == [first |-> Keep(a.first,b.first),
               src |-> IF 5 \in {a.src,b.src} THEN 5 ELSE Keep(a.src,b.src),
               bad |-> a.bad \/ b.bad]
Single(t) == [first |-> t, src |-> t, bad |-> FALSE]
Flag(b,h) == [b EXCEPT !.bad = @ \/ (word \in {333,500,2400} /\ h=7)]
Chosen == Merge(frozen,beat)
Readable == Chosen.src # 0 /\ ~Chosen.bad
Init == /\ word \in {333,500,800,2400}
        /\ hot=0 /\ cold=0 /\ alt=0 /\ beat=Empty /\ frozen=Empty
        /\ pending=0 /\ phase="idle" /\ seen={} /\ firstHR=0
        /\ firstRR=0 /\ complete={} /\ flagged=FALSE
Primary(t) == /\ hot'=Keep(hot,t)
              /\ alt'=IF hot # 0 /\ hot # t THEN Keep(alt,t) ELSE alt
              /\ seen'=seen \cup {t} /\ firstHR'=Keep(firstHR,t)
\* Kotlin groups are durable independently. Crash forgets only progress.
WriteHR == /\ phase="idle" /\ pending' \in Tags /\ Primary(pending') /\ phase'="hr"
           /\ UNCHANGED <<word,cold,beat,frozen,firstRR,complete,flagged>>
WriteRR == /\ phase="hr" /\ phase'="rr"
           /\ beat'=IF beat=Empty THEN Single(pending) ELSE beat
           /\ firstRR'=Keep(firstRR,pending)
           /\ UNCHANGED <<word,hot,cold,alt,frozen,pending,seen,firstHR,complete,flagged>>
Promote == /\ phase="rr" /\ phase'="promoted"
           /\ beat'=Merge(beat,Single(pending))
           /\ UNCHANGED <<word,hot,cold,alt,frozen,pending,seen,firstHR,firstRR,complete,flagged>>
CheckFill == /\ phase="promoted" /\ phase'="idle" /\ pending'=0
             /\ beat'=Flag(beat,hot) /\ complete'=complete \cup {pending}
             /\ flagged'=(flagged \/ (word # 800 /\ hot=7))
             /\ UNCHANGED <<word,hot,cold,alt,frozen,seen,firstHR,firstRR>>
Crash == /\ phase # "idle" /\ phase'="idle" /\ pending'=0
         /\ UNCHANGED <<word,hot,cold,alt,beat,frozen,seen,firstHR,firstRR,complete,flagged>>
\* Swift history writes both rows in one commit.
Bank == /\ phase="idle" /\ Primary(5)
        /\ beat'=Flag(Merge(beat,Single(5)),Keep(hot,5))
        /\ complete'=complete \cup {5} /\ firstRR'=Keep(firstRR,5)
        /\ flagged'=(flagged \/ (word # 800 /\ hot=7))
        /\ UNCHANGED <<word,cold,frozen,pending,phase>>
Compact == /\ phase="idle" /\ hot # 0
           /\ cold'=Keep(cold,hot) /\ frozen'=Merge(frozen,beat) /\ hot'=0 /\ beat'=Empty
           /\ UNCHANGED <<word,alt,pending,phase,seen,firstHR,firstRR,complete,flagged>>
AbortHour == /\ phase="idle" /\ hot # 0 /\ UNCHANGED vars
Next == WriteHR \/ WriteRR \/ Promote \/ CheckFill \/ Crash \/ Bank \/ Compact \/ AbortHour
ClockStable == Keep(cold,hot)=firstHR /\ Chosen.first=firstRR
HistoryWins == (5 \in complete) => Chosen.src=5
Quarantine == /\ Chosen.bad=flagged
              /\ (flagged => ~Readable)
              /\ (word=800 /\ firstRR # 0 => Readable)
BothOriginsSurvive == (complete=Tags /\ hot=0) => Tags \subseteq {cold,alt}
=============================================================================
