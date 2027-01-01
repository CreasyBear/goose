BEGIN;
CREATE TEMP TABLE fixtureDays AS
WITH RECURSIVE days(i) AS (VALUES(0) UNION ALL SELECT i+1 FROM days WHERE i < 13)
SELECT i, date('2025-02-01', printf('+%d days',i)) AS day,
       unixepoch('2025-02-01 05:00:00') + i*86400 AS midnight FROM days;
CREATE TEMP TABLE fixtureMinutes AS
WITH RECURSIVE minutes(m) AS (VALUES(0) UNION ALL SELECT m+1 FROM minutes WHERE m < 59)
SELECT m FROM minutes;

-- Fresh migrations stamp the empty default training program with a random id and wall clock.
UPDATE trainingProgram SET id='synthetic-empty-program', createdAtTs=0, updatedAtTs=0;
UPDATE pairedDevice SET status='paired', addedAt=0, lastSeenAt=0 WHERE id='my-whoop';
INSERT INTO pairedDevice(id,brand,model,sourceKind,capabilities,status,addedAt,lastSeenAt)
VALUES('whoop-SYNTH01','WHOOP','WHOOP 5.0','liveBLE','hr,hrv,spo2,skinTemp,sleep,strainLoad','active',1738386000,1739509200);
INSERT INTO hrSample(deviceId,ts,bpm)
SELECT 'whoop-SYNTH01', midnight+3600+60*m, 54+(m+i)%8 FROM fixtureDays CROSS JOIN fixtureMinutes;
INSERT INTO rrInterval(deviceId,ts,rrMs)
SELECT 'whoop-SYNTH01', midnight+3600+60*m, 930+(17*m+3*i)%93 FROM fixtureDays CROSS JOIN fixtureMinutes;
INSERT INTO skinTempSample(deviceId,ts,raw)
SELECT 'whoop-SYNTH01', midnight+3600, 3370+i FROM fixtureDays;
INSERT INTO stepSample(deviceId,ts,counter)
SELECT 'whoop-SYNTH01', midnight+36000, 3000+100*i FROM fixtureDays
UNION ALL SELECT 'whoop-SYNTH01', midnight+72000, 6000+100*i FROM fixtureDays;

-- Banked results, not a second implementation of the scoring models.
INSERT INTO dailyMetric(deviceId,day,totalSleepMin,efficiency,deepMin,remMin,lightMin,restingHr,avgHrv,
                        recovery,strain,respRateBpm,skinTempDevC,skinTempC,steps,spo2Pct)
SELECT 'whoop-SYNTH01-noop', day, CASE WHEN i<>7 THEN 450 END, CASE WHEN i<>7 THEN 0.9375 END,
       CASE WHEN i<>7 THEN 90 END, CASE WHEN i<>7 THEN 120 END, CASE WHEN i<>7 THEN 240 END,
       54+i%4, 42+i, 62+2*i, 5+i/4.0, 15.5, 0.125, 33.7+i/100.0, 6000+100*i,
       CASE WHEN i=9 THEN 95 END
FROM fixtureDays;
INSERT INTO dailyMetric(deviceId,day,spo2Pct) VALUES('my-whoop','2025-02-03',97.5);
INSERT INTO scoreInputProvenance(deviceId,day,key,sourceId)
SELECT 'whoop-SYNTH01-noop',day,'recovery','whoop-SYNTH01' FROM fixtureDays
UNION ALL SELECT 'whoop-SYNTH01-noop',day,'strain','whoop-SYNTH01' FROM fixtureDays;
INSERT INTO sleepSession(deviceId,startTs,endTs,efficiency,restingHr,avgHrv,stagesJSON)
SELECT 'whoop-SYNTH01-noop', midnight-3600, midnight+25200, 0.9375, 54+i%4, 42+i,
       printf('[{"stage":"light","start":%d,"end":%d},{"stage":"deep","start":%d,"end":%d},{"stage":"rem","start":%d,"end":%d},{"stage":"wake","start":%d,"end":%d}]',
              midnight-3600, midnight+10800, midnight+10800, midnight+16200,
              midnight+16200, midnight+23400, midnight+23400, midnight+25200)
FROM fixtureDays WHERE i<>7;
-- A bare CSV fragment overlaps the staged strap night. The handle must name the staged owner and its full span.
INSERT INTO sleepSession(deviceId,startTs,endTs,stagesJSON)
SELECT 'my-whoop', midnight+3600, midnight+10800,
       printf('[{"stage":"asleep","start":%d,"end":%d}]', midnight+3600, midnight+10800)
FROM fixtureDays WHERE i=4;
-- Post-delete state: no published sleep session, but raw strap biosignals and a canonical tombstone survive.
INSERT INTO dismissedSleep(deviceId,startTs,endTs,managementVisible)
SELECT 'my-whoop', midnight-3600, midnight+25200, 1 FROM fixtureDays WHERE i=7;

INSERT INTO metricSeries(deviceId,day,key,value) VALUES
    ('health-connect','2025-02-10','spo2',98),
    ('whoop-SYNTH01-noop','2025-02-10','spo2_candidate',94);
COMMIT;
