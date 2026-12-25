-- ============================================================================
-- V46: rc_vendor_operator_map seeded — the five operators A1Topup actually
--      supports, plus three inert reference rows for Jio/Airtel/VI
-- ============================================================================
-- ⚠ THE CAP MOVES WITH THIS FILE. spring.flyway.target went 45 -> 46 in
-- application.properties and application-container.properties, owner
-- decision 2026-12-24. Recorded here rather than in a commit message alone,
-- per OWNER-GATE.md: raising the cap is a deliberate act and never a side
-- effect of adding a file.
--
-- WHY NOW, AND WHY ONLY FIVE. V44's own comment (§7 step 2) deliberately left
-- this table empty rather than guess a vendor code wrong in an append-only
-- migration. The codes below are confirmed, not guessed:
--
--   BSNL    -> BR   Confirmed with the owner 2026-12-24: this shop sells
--                   BSNL-STV specifically, not plain BSNL-TOPUP (BT). (The
--                   owner's first recollection was BT; corrected to BR after
--                   checking - recorded here because the correction is the
--                   fact that matters, not the first guess.)
--   DISHTV  -> DTV  design-vendor-gateway.md §1's own table.
--   AIRLTV  -> ATV  design-vendor-gateway.md §1's own table (Airtel Digital TV).
--   TATASKY -> TTV  github.com/A1topup/a1topup-recharge-api's public operator
--                   table (Tata Play, formerly Tata Sky) - A1Topup's own §1
--                   table didn't list this one; cross-checked against a
--                   second source since the authenticated portal was not
--                   reachable in-session (a logged-out fetch of
--                   business.a1topup.com/developer_api returns the login
--                   page, not the operator tables).
--   VIDCTV  -> VTV  same source (Videocon d2h).
--
-- ⚠ BIG TV IS DELIBERATELY ABSENT, AND STAYS ABSENT — not an oversight.
-- Confirmed with the owner 2026-12-24: A1Topup does not offer Big TV as an
-- operator at all; it is not a "find the code" gap like the other four were.
-- This overturns next-session-vendor-gateway-backend.md's framing (and
-- design-vendor-gateway.md §9.3's) that this shop's A1Topup-routed TV
-- operators are "BSNL and the five... TV operators" going live together -
-- BIGTV was never actually one of them, and no future migration should add
-- a row for it unless A1Topup's own offering changes. BIGTV's
-- DEFAULT_ROUTE_CODE stays A1TOPUP regardless (recharge-technical-decisions.md
-- §8 territory, not reopened here) - with no mapping row, every submit
-- attempt for it will keep returning a CONFIG VENDOR_ERROR and the recharge
-- stays fully manual, exactly as it does today. That is the correct,
-- already-built behaviour for an operator its vendor cannot actually serve,
-- not a bug to fix.
--
-- VENDOR_CIRCLE_CODE is NULL for all eight rows, by design, not by omission:
-- confirmed 2026-12-24 that the real sandbox does not validate circlecode at
-- all (tested with both a DTH operator and both BSNL candidates, circlecode
-- 0 and a deliberately bogus value - identical Success either way), and
-- there is no shop-web UI to collect a real one per recharge. A1TopupGateway
-- already sends circlecode=0 when this column is NULL.
--
-- THREE MORE ROWS, DELIBERATELY INERT — ARTL/RJIO/VI, added 2026-12-24 at
-- the owner's explicit request as a standing fallback reference, NOT a
-- routing change:
--
--   ARTL -> A    Airtel, github.com/A1topup/a1topup-recharge-api's table.
--   RJIO -> RC   Jio, same source.
--   VI   -> I    The owner's own deliberate choice, not a lookup: VI is the
--                merged Vodafone-Idea entity (V20 retired IDEA/VDFN into it)
--                and A1Topup's vendor-side catalogue still only knows the
--                pre-merger names (I=Idea, V=Vodafone) - "always use I" is
--                the owner saying which of those two this shop's VI maps to
--                if this is ever used, not a fact looked up anywhere.
--
-- ⚠ THESE THREE DO NOTHING TODAY, AND MUST NOT BE READ AS REOPENING §9.3.
-- design-vendor-gateway.md §9.3: "Decided 2026-12-22: A1Topup only, for now.
-- Jio and Airtel are DIRECT-routed (no vendor involved) and stay fully
-- manual." ARTL/RJIO/VI's DEFAULT_ROUTE_CODE is still DIRECT, unchanged by
-- this file - RechargeGatewayService.eligibleVendor checks the RECHARGE'S
-- OWN ROUTE_CODE first, and no rc_vendor row serves DIRECT, so these three
-- mapping rows are never even reached by submit()/checkStatus(). They exist
-- only so the data is on hand if that routing decision is ever revisited -
-- recharge-technical-decisions.md §8 territory, explicitly not reopened
-- here. The owner's own words: "current default are the final and
-- legitimate one, no excuse in that."
-- ============================================================================

SELECT 'V46: seeding rc_vendor_operator_map...' AS Status;

INSERT IGNORE INTO rc_vendor_operator_map (VENDOR_CODE, OPERATOR_CODE, VENDOR_OPERATOR_CODE) VALUES
    ('A1TOPUP_API', 'BSNL',    'BR'),
    ('A1TOPUP_API', 'DISHTV',  'DTV'),
    ('A1TOPUP_API', 'AIRLTV',  'ATV'),
    ('A1TOPUP_API', 'TATASKY', 'TTV'),
    ('A1TOPUP_API', 'VIDCTV',  'VTV'),
    ('A1TOPUP_API', 'ARTL',    'A'),
    ('A1TOPUP_API', 'RJIO',    'RC'),
    ('A1TOPUP_API', 'VI',      'I');

SELECT 'V46: complete.' AS Status;
