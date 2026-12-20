import { nodeApiRequest } from "@ontomato/platform-core/utils/api";
import { principalDirectoryResponseSchema, type PrincipalDirectoryRequest } from "@ontomato/contracts/principal-directory";

export async function knowledgeMembers(request: PrincipalDirectoryRequest, signal?: AbortSignal) {
  const response = await nodeApiRequest("/api/data-query/platform/identity/principals", {
    method: "POST", body: JSON.stringify(request), signal,
  });
  return principalDirectoryResponseSchema.parse(await response.json()).options;
}
