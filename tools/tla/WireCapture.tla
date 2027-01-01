----------------------------- MODULE WireCapture -----------------------------
EXTENDS Naturals, FiniteSets
VARIABLE c
Off == {124,125,139}
InitRecord == [phase |-> "Idle", pending |-> FALSE, confirmed |-> {}, quiet |-> 0,
             lease |-> "Free", epoch |-> 0, link |-> TRUE, postPacket |-> FALSE]
BeginHistory == /\ c.lease = "Free" /\ c.link /\ c.phase = "Idle"
                /\ c' = [c EXCEPT !.lease = "History"]
EndHistory == /\ c.lease = "History" /\ c' = [c EXCEPT !.lease = "Free"]
Acquire == /\ c.lease = "Free" /\ c.phase = "Idle" /\ c.link
           /\ c' = [c EXCEPT !.lease = "Clasp", !.phase = "Recording"]
Stop == /\ c.phase = "Recording"
        /\ c' = [c EXCEPT !.phase = "Stopping", !.pending = TRUE, !.quiet = 0,
                  !.confirmed = {}, !.postPacket = FALSE]
Reply == /\ c.phase = "Stopping" /\ c.link
         /\ \E op \in Off, epoch \in 0..1, ok \in BOOLEAN :
               IF epoch # c.epoch THEN c' = c
               ELSE IF ok THEN c' = [c EXCEPT !.confirmed = @ \cup {op}]
                    ELSE c' = [c EXCEPT !.confirmed = @ \ {op}, !.quiet = 0]
Packet == /\ c.phase = "Stopping" /\ c.link
          /\ c' = [c EXCEPT !.quiet = 0, !.postPacket = TRUE]
Tick == /\ c.phase = "Stopping" /\ c.link /\ c.confirmed = Off /\ c.quiet < 10
        /\ c' = [c EXCEPT !.quiet = @+1, !.postPacket = FALSE]
Drop == /\ c.phase = "Stopping" /\ c.link /\ c.epoch = 0
        /\ c' = [c EXCEPT !.link = FALSE, !.confirmed = {}, !.quiet = 0]
Replay == /\ c.pending /\ ~c.link
          /\ c' = [c EXCEPT !.epoch = 1, !.link = TRUE, !.confirmed = {}, !.quiet = 0]
Verify == /\ c.phase = "Stopping" /\ c.link /\ c.confirmed = Off /\ c.quiet >= 10
          /\ \E saved \in BOOLEAN : IF saved THEN c' = [c EXCEPT !.phase = "Persisting",
                 !.lease = "Free", !.pending = FALSE] ELSE c' = c
Init == c = InitRecord
Commit == /\ c.phase = "Persisting" /\ c' = InitRecord
Next == BeginHistory \/ EndHistory \/ Acquire \/ Stop \/ Reply \/ Packet \/ Tick \/ Drop \/ Replay \/ Verify \/ Commit
NoPrematureRelease == c.pending => c.lease = "Clasp"
ConfirmedCessation == c.phase = "Persisting" => c.confirmed = Off /\ c.quiet = 10 /\ ~c.postPacket /\ ~c.pending
DisconnectedStop == ~c.link => c.pending /\ c.confirmed = {} /\ c.quiet = 0
NoSimultaneous == c.lease = "History" => ~c.pending /\ c.phase # "Recording"
RepliesImplyQuiet == c.confirmed = Off => ~c.pending
=============================================================================
