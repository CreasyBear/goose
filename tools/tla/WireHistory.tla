-------------------------- MODULE WireHistory --------------------------
EXTENDS Naturals, FiniteSets
VARIABLE h
Init == h \in [host : {"Android","iOS"}, phase : {"Open"}, armed : BOOLEAN,
        revoked : {FALSE}, stale : {FALSE}, rows : {FALSE}, rejects : {FALSE},
        token : {0}, localOnly : {FALSE}, block : {FALSE}, native : {FALSE},
        durable : {{}}, submitted : {{}}, chunk : {1}, slot : {1}, sends : {0},
        marked : {FALSE}, width : {0}, alias : {FALSE}, rawOn : BOOLEAN]
A == h.host = "Android"
Consent == h.armed /\ ~h.revoked
Full == h.width = 8
NeedCore == A /\ Consent /\ Full /\ ~h.localOnly
NeedRaw == h.rows /\ (A \/ h.rawOn)
Proof == {"decoded","reject","raw","ledger","cursor"}
Buffer == /\ h.phase = "Open"
          /\ \E reject \in BOOLEAN : h' = [h EXCEPT !.rows = TRUE, !.rejects = @ \/ reject]
Start == /\ h.phase = "Open"
         /\ h' = [h EXCEPT !.rows = FALSE, !.rejects = FALSE]
End == /\ h.phase = "Open"
       /\ \E n \in {0,4,8}, alt \in BOOLEAN :
           LET frameBytes == 21 + n + 4
               canClassify == n >= 4 /\ ~alt
               swiftSlice == canClassify /\ frameBytes >= 29
           IN IF ~A /\ ~swiftSlice THEN h' = [h EXCEPT !.rows = TRUE]
              ELSE h' = [h EXCEPT !.width = n, !.alias = alt,
                  !.localOnly = @ \/ (A /\ n < 8), !.phase = "Decode",
                  !.token = IF A THEN n ELSE IF swiftSlice THEN 8 ELSE 0]
Invalid == /\ h.phase = "Open" /\ h' = h
Revoke == /\ h.phase \notin {"Closed","Fault","Sent"} /\ Consent
          /\ h' = [h EXCEPT !.revoked = TRUE]
Retire == /\ A /\ h.phase \notin {"Closed","Fault"}
          /\ h' = [h EXCEPT !.stale = TRUE, !.phase = "Closed"]
Decode == /\ h.phase = "Decode"
          /\ h' = [h EXCEPT !.native = NeedCore /\ ~h.alias,
                     !.durable = @ \cup {"decoded"}, !.phase = "Reject"]
Reject == /\ h.phase = "Reject"
          /\ \E cap \in BOOLEAN :
              IF h.rejects /\ cap /\ A THEN h' = [h EXCEPT !.phase = "Fault"]
              ELSE h' = [h EXCEPT !.phase = "Raw",
                 !.durable = IF h.rejects /\ cap THEN @ ELSE @ \cup {"reject"}]
Raw == /\ h.phase = "Raw"
       /\ h' = [h EXCEPT !.phase = IF A THEN IF NeedCore /\ ~h.native THEN "Fault"
                           ELSE "Ledger" ELSE "Cursor",
                  !.durable = IF NeedRaw \/ ~h.rows THEN @ \cup {"raw"} ELSE @]
Ledger == /\ h.phase = "Ledger"
          /\ h' = [h EXCEPT !.durable = @ \cup {"ledger"},
                    !.phase = IF h.token = 0 THEN "Local" ELSE "Cursor"]
Cursor == /\ h.phase = "Cursor"
          /\ h' = [h EXCEPT !.durable = @ \cup {"cursor"}, !.phase = "Decision"]
Fail == /\ ((h.phase = "Decode" /\ (h.rows \/ NeedCore)) \/ h.phase \in {"Ledger","Cursor"}
           \/ (h.phase = "Reject" /\ h.rejects) \/ (h.phase = "Raw" /\ NeedRaw))
        /\ h' = [h EXCEPT !.phase = "Fault"]
Eligible == Consent /\ (~A \/ (Full /\ ~h.localOnly /\ ~h.block /\ h.slot \notin h.submitted))
Decide == /\ h.phase = "Decision"
          /\ h' = [h EXCEPT !.phase = IF Eligible THEN "Queued" ELSE "Local",
                    !.marked = ~A]
Dispatch == /\ h.phase = "Queued"
            /\ \E accepted \in BOOLEAN :
                IF Consent /\ accepted THEN
                   h' = [h EXCEPT !.submitted = @ \cup {h.slot}, !.sends = @+1, !.phase = "Sent"]
                ELSE h' = [h EXCEPT !.block = A, !.phase = "Local"]
Repeat == /\ h.phase \in {"Sent","Local"} /\ h.chunk = 1
          /\ \E key \in {1,2} :
              h' = [h EXCEPT !.phase = "Open", !.slot = key, !.chunk = 2, !.durable = {},
                 !.native = FALSE, !.width = 0, !.alias = FALSE, !.token = 0,
                 !.rows = FALSE, !.rejects = FALSE, !.marked = FALSE]
Close == /\ h.phase \in {"Open","Sent","Local","Fault"} /\ h' = [h EXCEPT !.phase = "Closed"]
Done == /\ h.phase = "Closed" /\ h' = h
Next == Buffer \/ Start \/ End \/ Invalid \/ Revoke \/ Retire \/ Decode \/ Reject \/ Raw
        \/ Ledger \/ Cursor \/ Fail \/ Decide \/ Dispatch \/ Repeat \/ Close \/ Done
AndroidProof == A /\ h.phase = "Sent" => Proof \subseteq h.durable /\ h.native /\ Full /\ ~h.localOnly
NoReplay == A => Cardinality(h.submitted) = h.sends
DispatchOwnership == h.phase = "Sent" => ~h.stale /\ Consent /\ ~h.block
NoTrimOnFailure == h.phase = "Fault" => h.sends < h.chunk
LocalFirst == h.phase \in {"Queued","Sent"} => {"decoded","cursor"} \subseteq h.durable
NoSyntheticToken == h.phase = "Sent" => h.token <= h.width
MarkerMeansSubmission == h.phase = "Local" /\ h.marked => h.slot \in h.submitted
AllRejectsDurable == h.phase = "Sent" /\ h.rejects => "reject" \in h.durable
=============================================================================
