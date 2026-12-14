import { readStoredPanelOperationIntent, type PanelOperationIntent, type PanelOperationOutcome } from "@ontomato/contracts/panel-agent";
import type { PanelObjectIdentity } from "@ontomato/contracts/panel-manifest";
import type { AgentSessionRef } from "@ontomato/contracts/agent-channel";
import { OnnPgPool } from "@ontomato/onn-core-adapter";
import { getPostgresPool, qualifiedTable as t } from "../../infrastructure/postgres";
import { HttpError } from "../../utils/errors";
import type { AssistantOwner } from "../assistant/store";

import { panelSecretStore } from "./secret-store";

const db = () => getPostgresPool();
export const panelOperationStore = {
  async get(owner: AssistantOwner, id: string) {
    const row = (await db().query(`SELECT intent FROM ${t("panel_operation_intents")} WHERE domain_id=$1 AND owner_id=$2 AND id=$3`, [owner.domainId,owner.userId,id])).rows[0];
    if (!row) throw new HttpError(404,"Operation intent not found","NOT_FOUND");
    return readStoredPanelOperationIntent(row.intent);
  },
  async find(owner: AssistantOwner, id: string) {
    const row = (await db().query(`SELECT intent,owner_id FROM ${t("panel_operation_intents")} WHERE domain_id=$1 AND id=$2`, [owner.domainId,id])).rows[0];
    if (!row) return null;
    if (row.owner_id !== owner.userId) throw new HttpError(403,"Operation belongs to another user","FORBIDDEN");
    return readStoredPanelOperationIntent(row.intent);
  },
  async insert(owner: AssistantOwner, intent: PanelOperationIntent) {
    const questionId = intent.source.kind === "agent-page" ? intent.source.questionId : null;
    await db().query(`INSERT INTO ${t("panel_operation_intents")} (domain_id,id,owner_id,question_id,intent) VALUES($1,$2,$3,$4,$5) ON CONFLICT(domain_id,id) DO NOTHING`, [owner.domainId,intent.intentId,owner.userId,questionId,intent]);
    return this.get(owner,intent.intentId);
  },
  async findByAgentToolCall(owner: AssistantOwner, runId: string, toolCallId: string) {
    const row = (await db().query(
      `SELECT intent FROM ${t("panel_operation_intents")}
       WHERE domain_id=$1 AND owner_id=$2
         AND intent->'source'->>'kind'='agent-page'
         AND intent->'source'->>'runId'=$3
         AND intent->'source'->>'toolCallId'=$4
       LIMIT 1`,
      [owner.domainId, owner.userId, runId, toolCallId],
    )).rows[0];
    return row ? readStoredPanelOperationIntent(row.intent) : null;
  },
  async findAgentPageQuestion(owner: AssistantOwner, questionId: string) {
    const row = (await db().query(
      `SELECT intent FROM ${t("panel_operation_intents")}
       WHERE domain_id=$1 AND owner_id=$2 AND question_id=$3
         AND intent->'source'->>'kind'='agent-page'
       LIMIT 1`,
      [owner.domainId, owner.userId, questionId],
    )).rows[0];
    return row ? readStoredPanelOperationIntent(row.intent) : null;
  },
  async cancelIntent(owner: AssistantOwner, id: string, reason: { code: string; message: string }): Promise<boolean> {
    const result = await db().query(
      `UPDATE ${t("panel_operation_intents")}
       SET intent=jsonb_set(intent,'{invalidated}',$4::jsonb)
       WHERE domain_id=$1 AND owner_id=$2 AND id=$3
         AND intent->>'dispatched'='false'
         AND intent->'invalidated' IS NULL
       RETURNING id`,
      [owner.domainId, owner.userId, id, JSON.stringify(reason)],
    );
    if (result.rowCount) panelSecretStore.remove(owner, id);
    return (result.rowCount ?? 0) > 0;
  },
  async cancelPendingAgentPageQuestion(
    owner: AssistantOwner,
    questionId: string,
    reason: { code: string; message: string },
  ): Promise<{ intentId: string; intent?: PanelOperationIntent } | null> {
    const row = (await db().query<{ id: string; intent?: unknown }>(
      `UPDATE ${t("panel_operation_intents")}
       SET intent=jsonb_set(intent,'{invalidated}',$4::jsonb)
       WHERE domain_id=$1 AND owner_id=$2 AND question_id=$3
         AND intent->'source'->>'kind'='agent-page'
         AND intent->>'dispatched'='false'
         AND intent->'invalidated' IS NULL
       RETURNING id, intent`,
      [owner.domainId, owner.userId, questionId, JSON.stringify(reason)],
    )).rows[0];
    if (!row) return null;
    panelSecretStore.remove(owner, row.id);
    if (row.intent === undefined) return { intentId: row.id };
    const parsed = readStoredPanelOperationIntent(row.intent);
    return parsed.kind === "current" ? { intentId: row.id, intent: parsed.intent } : { intentId: row.id };
  },
  async invalidatePendingMatchingIntents(
    owner: AssistantOwner,
    excludeIntentId: string,
    match: { handlerRef: string; matchInputValues: Readonly<Record<string, unknown>> },
    reason: { code: string; message: string },
  ): Promise<PanelOperationIntent[]> {
    if (db() instanceof OnnPgPool) {
      const { rows } = await db().query<{ id: string; intent: unknown }>(
        `SELECT id, intent FROM ${t("panel_operation_intents")}
         WHERE domain_id=$1 AND owner_id=$2 AND id<>$3
           AND intent->'source'->>'kind'='agent-page'
           AND question_id IS NOT NULL
           AND intent->>'dispatched'='false'
           AND intent->'invalidated' IS NULL
           AND intent->'operation'->>'handlerRef'=$4`,
        [owner.domainId, owner.userId, excludeIntentId, match.handlerRef],
      );
      const settled: PanelOperationIntent[] = [];
      for (const row of rows) {
        const parsed = readStoredPanelOperationIntent(row.intent);
        if (parsed.kind !== "current") continue;
        const callObj = "call" in parsed.intent ? (parsed.intent.call as { input?: { values?: Record<string, unknown> } } | undefined) : undefined;
        const vals = callObj?.input?.values ?? {};
        const matches = Object.entries(match.matchInputValues).every(([k, v]) => JSON.stringify(vals[k]) === JSON.stringify(v));
        if (!matches) continue;
        await db().query(
          `UPDATE ${t("panel_operation_intents")} SET intent=jsonb_set(intent,'{invalidated}',$4::jsonb)
           WHERE domain_id=$1 AND owner_id=$2 AND id=$3`,
          [owner.domainId, owner.userId, row.id, JSON.stringify(reason)],
        );
        panelSecretStore.remove(owner, row.id);
        settled.push({ ...parsed.intent, invalidated: reason });
      }
      return settled;
    }
    const { rows } = await db().query<{ id: string; intent: unknown }>(
      `UPDATE ${t("panel_operation_intents")}
       SET intent=jsonb_set(intent,'{invalidated}',$6::jsonb)
       WHERE domain_id=$1 AND owner_id=$2 AND id<>$3
         AND intent->'source'->>'kind'='agent-page'
         AND question_id IS NOT NULL
         AND intent->>'dispatched'='false'
         AND intent->'invalidated' IS NULL
         AND intent->'operation'->>'handlerRef'=$4
         AND intent->'call'->'input'->'values' @> $5::jsonb
       RETURNING id, intent`,
      [owner.domainId, owner.userId, excludeIntentId, match.handlerRef, JSON.stringify(match.matchInputValues), JSON.stringify(reason)],
    );
    const settled: PanelOperationIntent[] = [];
    for (const row of rows) {
      panelSecretStore.remove(owner, row.id);
      const parsed = readStoredPanelOperationIntent(row.intent);
      if (parsed.kind === "current") settled.push(parsed.intent);
    }
    return settled;
  },
  async invalidatePendingObjectWrites(
    owner: AssistantOwner,
    excludeIntentId: string,
    objects: readonly PanelObjectIdentity[],
    reason: { code: string; message: string },
  ): Promise<void> {
    if (db() instanceof OnnPgPool) {
      if (objects.length === 0) return;
      const targetKeys = new Set(objects.map((o) => `${o.objectType}::${o.primaryKey}`));
      const { rows } = await db().query<{ id: string; intent: unknown }>(
        `SELECT id, intent FROM ${t("panel_operation_intents")}
         WHERE domain_id=$1 AND owner_id=$2 AND id<>$3
           AND intent->'source'->>'kind'='agent-page'
           AND question_id IS NOT NULL
           AND intent->>'dispatched'='false'
           AND intent->'invalidated' IS NULL`,
        [owner.domainId, owner.userId, excludeIntentId],
      );
      for (const row of rows) {
        const raw = row.intent as {
          call?: { target?: { kind?: string; objectType?: string; primaryKey?: string } };
          calls?: Array<{ target?: { kind?: string; objectType?: string; primaryKey?: string } }>;
        } | null;
        const allCalls = [...(raw?.call ? [raw.call] : []), ...(Array.isArray(raw?.calls) ? raw.calls : [])];
        const hit = allCalls.some(
          (c) => c?.target?.kind === "object" && targetKeys.has(`${c.target.objectType}::${c.target.primaryKey}`),
        );
        if (!hit) continue;
        await db().query(
          `UPDATE ${t("panel_operation_intents")} SET intent=jsonb_set(intent,'{invalidated}',$4::jsonb)
           WHERE domain_id=$1 AND owner_id=$2 AND id=$3`,
          [owner.domainId, owner.userId, row.id, JSON.stringify(reason)],
        );
        panelSecretStore.remove(owner, row.id);
      }
      return;
    }
    const targets = objects.map(({ objectType, primaryKey }) => ({ target: { kind: "object", objectType, primaryKey } }));
    const { rows } = await db().query<{ id: string }>(
      `UPDATE ${t("panel_operation_intents")}
       SET intent=jsonb_set(intent,'{invalidated}',$5::jsonb)
       WHERE domain_id=$1 AND owner_id=$2 AND id<>$3
         AND intent->'source'->>'kind'='agent-page'
         AND question_id IS NOT NULL
         AND intent->>'dispatched'='false'
         AND intent->'invalidated' IS NULL
         AND EXISTS (
           SELECT 1 FROM jsonb_array_elements($4::jsonb) AS affected(call)
           WHERE intent->'call' @> affected.call
              OR intent->'calls' @> jsonb_build_array(affected.call)
         )
       RETURNING id`,
      [owner.domainId, owner.userId, excludeIntentId, JSON.stringify(targets), JSON.stringify(reason)],
    );
    for (const { id } of rows) panelSecretStore.remove(owner, id);
  },
  async claim(owner: AssistantOwner, intent: PanelOperationIntent) {
    return (await db().query(`UPDATE ${t("panel_operation_intents")} SET intent=$4::jsonb WHERE domain_id=$1 AND owner_id=$2 AND id=$3 AND intent->>'dispatched'='false' AND intent->'invalidated' IS NULL RETURNING id`, [owner.domainId,owner.userId,intent.intentId,{...intent,dispatched:true}])).rowCount !== 0;
  },
  async outcome(owner: AssistantOwner, id: string, outcome: PanelOperationOutcome) {
    await db().query(`UPDATE ${t("panel_operation_intents")} SET intent=jsonb_set(intent,'{outcome}',$4::jsonb) WHERE domain_id=$1 AND owner_id=$2 AND id=$3`, [owner.domainId,owner.userId,id,JSON.stringify(outcome)]);
  },
  async settings(owner: AssistantOwner, root: AgentSessionRef) {
    const row = (await db().query(`SELECT confirm_before_execute FROM ${t("panel_operation_settings")} WHERE domain_id=$1 AND owner_id=$2 AND provider_id=$3 AND session_id=$4`, [owner.domainId,owner.userId,root.providerId,root.sessionId])).rows[0];
    return {rootSession:root,confirmBeforeExecute:row ? Boolean(row.confirm_before_execute) : true};
  },
  async setSettings(owner: AssistantOwner, root: AgentSessionRef, confirm: boolean) {
    await db().query(`INSERT INTO ${t("panel_operation_settings")} AS settings (domain_id,owner_id,provider_id,session_id,confirm_before_execute) VALUES($1,$2,$3,$4,$5) ON CONFLICT(domain_id,provider_id,session_id) DO UPDATE SET confirm_before_execute=EXCLUDED.confirm_before_execute WHERE settings.owner_id=EXCLUDED.owner_id`, [owner.domainId,owner.userId,root.providerId,root.sessionId,confirm]);
    return this.settings(owner,root);
  },
};
