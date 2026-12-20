import type { ErrorBodyParams, PlatformErrorBody, PlatformFieldError } from "@ontomato/contracts/error-body";

export interface HttpErrorOptions {
  readonly fieldErrors?: readonly PlatformFieldError[];
  readonly params?: ErrorBodyParams;
  /** True when `message` was explicitly localized in the reader's language by its owner (Tier 2). */
  readonly localized?: boolean;
  /** Technical/English diagnostic detail kept collapsed in shared error presentation. */
  readonly technicalDetail?: string;
  /** Origin of the error when constructed from a downstream Java response. */
  readonly source?: "java" | "workbench";
  /** Pre-built unified error body when the owner supplies an explicit Tier-2/Tier-3 payload. */
  readonly problem?: PlatformErrorBody;
}

export class HttpError extends Error {
  readonly fieldErrors?: readonly PlatformFieldError[];
  readonly params?: ErrorBodyParams;
  readonly localized?: boolean;
  readonly technicalDetail?: string;
  readonly source?: "java" | "workbench";
  readonly problem?: PlatformErrorBody;

  constructor(
    readonly status: number,
    message: string,
    readonly code?: string,
    readonly details?: unknown,
    options?: HttpErrorOptions,
  ) {
    super(message);
    this.fieldErrors = options?.fieldErrors;
    this.params = options?.params;
    this.localized = options?.localized;
    this.technicalDetail = options?.technicalDetail;
    this.source = options?.source;
    this.problem = options?.problem;
  }
}

export function toErrorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}
