import type { AgentHostAgent } from "@ontomato/contracts/agent-host";
import type { PageSkillContext } from "@ontomato/contracts/page-context";
import type { PanelConversationEntry } from "@ontomato/contracts/panel-conversation-entry";
import type { PageCounter } from "./page-counter";
import { entryAgent } from "./page-composer-entry";

/*
 * Which agent a page's composer talks to is decided once, here (overall design "Applications and shells"): the foot
 * composer at the bottom of a page and an inline conversation entry inside it are the same composer in two shapes, so
 * both read this one's candidates and start from this one's choice. A page with its own skill declaration is answered
 * by the page's directory — the agents carrying it, its registered default and which candidate is which preset — and a
 * page without one offers the counter's whole list with nothing of its own.
 */

/** The candidates one page's composer offers, whoever draws it. */
export interface PageComposerCandidates {
  /** The enabled candidates the reader may pick among. */
  readonly agents: readonly AgentHostAgent[];
  /** The page's registered default, as the directory answered it — offered or already gone. */
  readonly defaultAgentId: string | null;
  /** Which candidate is which preset in this domain, as the directory answered it. */
  readonly presetAgentIds: Readonly<Record<string, string>> | undefined;
  /** Whether these are the page's own candidates: false where the page declared nothing and the whole list answers. */
  readonly own: boolean;
}

/**
 * Whether a candidate read refusal is a permission denial (403 / FORBIDDEN) rather than a load or configuration
 * failure. A permission refusal means the reader holds no mapping for the page: every composer of it hides like it does
 * for empty candidates, instead of showing an error where the page is blameless.
 */
export function composerCandidatesForbidden(reason: unknown): boolean {
  const error = reason as { code?: unknown; status?: unknown } | null;
  return error?.status === 403 || error?.code === "FORBIDDEN";
}

/**
 * Reads the candidates one page's composers offer. The page's own directory answers for a page with a skill — its
 * refusal (the reader holds no mapping for the page, or a registered default that is gone) travels with the answer as
 * the page's configuration error; a page without a declaration offers the counter's whole list.
 */
export async function readPageComposerCandidates(
  counter: PageCounter,
  skill: PageSkillContext | null | undefined,
): Promise<PageComposerCandidates> {
  if (skill) {
    const { agents, defaultAgentId, presetAgentIds } = await counter.pageAgents(skill);
    return {
      agents: agents.filter((agent) => agent.enabled),
      defaultAgentId: defaultAgentId ?? null,
      presetAgentIds,
      own: true,
    };
  }
  const list = await counter.agents();
  return {
    agents: list.filter((agent) => agent.enabled),
    defaultAgentId: null,
    presetAgentIds: undefined,
    own: false,
  };
}

/**
 * Who a page's composer starts on. The entry's own declared target wins when it resolves among the page's candidates —
 * an inline composer is itself an entry and starts on the agent it is declared for — then the page's registered
 * default; the agent the counter last used only where the page declared nothing of its own (a page with a skill starts
 * from its default even when the reader last talked to another one); else the first candidate.
 */
export function composerInitialAgent(
  candidates: PageComposerCandidates,
  remembered: string | null | undefined,
  target?: PanelConversationEntry["target"],
): string | null {
  const offered = (id: string | null | undefined) => candidates.agents.some((agent) => agent.id === id);
  if (target) {
    const resolved = entryAgent(target, candidates.agents, candidates.defaultAgentId, candidates.presetAgentIds);
    if (resolved.ok) return resolved.agentId;
  }
  if (offered(candidates.defaultAgentId)) return candidates.defaultAgentId!;
  if (!candidates.own && offered(remembered)) return remembered!;
  return candidates.agents[0]?.id ?? null;
}
