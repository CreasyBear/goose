------------------------ MODULE StoreDirty ------------------------
EXTENDS Naturals
\* One required day, one read owner, no restricted-interval or split/merge shortcut.
\* revision = relevant monotonic input mark; floor = independent aux-retention change.
VARIABLES rev, floor, sem, stage, entry, probe, daily, shadow, fingerprint, watermark
vars == <<rev,floor,sem,stage,entry,probe,daily,shadow,fingerprint,watermark>>
None == <<>>
Key == <<rev,floor>>
Print == <<rev,floor,sem>>
Project(p) == IF p=None THEN None ELSE <<p[1],p[2]>>
Init == /\ rev=0 /\ floor=0 /\ sem=0 /\ stage="idle"
        /\ entry=None /\ probe=None /\ daily=None /\ shadow=None
        /\ fingerprint=None /\ watermark=None
Mutate == /\ rev<2 /\ rev'=rev+1
          /\ UNCHANGED <<floor,sem,stage,entry,probe,daily,shadow,fingerprint,watermark>>
AgeAux == /\ floor=0 /\ floor'=1
          /\ UNCHANGED <<rev,sem,stage,entry,probe,daily,shadow,fingerprint,watermark>>
Setting == /\ stage="idle" /\ sem=0 /\ sem'=1
           /\ UNCHANGED <<rev,floor,stage,entry,probe,daily,shadow,fingerprint,watermark>>
Skip == /\ stage="idle" /\ watermark=Key /\ UNCHANGED vars
Start == /\ stage="idle" /\ stage'="checking" /\ entry'=Key
         /\ UNCHANGED <<rev,floor,sem,probe,daily,shadow,fingerprint,watermark>>
\* Start may also be forced when watermark matches. Normal reuse checks all fields.
Reuse == /\ stage="checking" /\ daily # None /\ fingerprint=Print
         /\ stage'="reused" /\ probe'=Print
         /\ UNCHANGED <<rev,floor,sem,entry,daily,shadow,fingerprint,watermark>>
Scan == /\ stage="checking" /\ stage'="scanned" /\ probe'=Print
        /\ UNCHANGED <<rev,floor,sem,entry,daily,shadow,fingerprint,watermark>>
Retire == /\ stage="scanned" /\ stage'="ready"
          /\ fingerprint'=IF fingerprint # None /\ fingerprint[1]=probe[1]
                            THEN None ELSE fingerprint
          /\ UNCHANGED <<rev,floor,sem,entry,probe,daily,shadow,watermark>>
Save == /\ stage="ready" /\ daily'=probe /\ stage'="saved"
        /\ UNCHANGED <<rev,floor,sem,entry,probe,shadow,fingerprint,watermark>>
Vitals == /\ stage="saved" /\ shadow'=probe /\ stage'="vitals"
          /\ UNCHANGED <<rev,floor,sem,entry,probe,daily,fingerprint,watermark>>
Publish == /\ stage="vitals" /\ fingerprint'=probe /\ stage'="printed"
           /\ UNCHANGED <<rev,floor,sem,entry,probe,daily,shadow,watermark>>
Finish == /\ stage \in {"printed","reused"} /\ watermark'=entry /\ stage'="idle"
          /\ entry'=None /\ probe'=None
          /\ UNCHANGED <<rev,floor,sem,daily,shadow,fingerprint>>
Fail == /\ stage # "idle" /\ stage'="idle" /\ entry'=None /\ probe'=None
        /\ UNCHANGED <<rev,floor,sem,daily,shadow,fingerprint,watermark>>
Next == Mutate \/ AgeAux \/ Setting \/ Skip \/ Start \/ Reuse \/ Scan \/ Retire \/ Save \/ Vitals \/ Publish \/ Finish \/ Fail
ReusableHasBoth == (fingerprint=Print) => (daily=Print /\ shadow=Print)
ReusedSnapshot == (stage="reused") => (daily=probe /\ shadow=probe)
PrintedTogether == (stage="printed") => (daily=probe /\ shadow=probe /\ fingerprint=probe)
RevisionFence == (watermark=Key) => Project(daily)=Key
\* Deliberately stronger than the implementation: excludes in-flight mutations.
AlwaysCurrent == (stage="idle" /\ daily # None) => Project(daily)=Key
=============================================================================
