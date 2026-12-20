import { tForLocale } from "../../i18n";
import type { InvalidSkillPackageError } from "./manifest";

/** Format the concrete validation reason of an `InvalidSkillPackageError` in the reader's language. */
export function formatInvalidSkillPackageReason(error: InvalidSkillPackageError, locale?: string): string {
  return error.reason ? tForLocale(locale, error.reason.key, error.reason.params) : error.message;
}

/** Format the full reader-facing refusal message for an `InvalidSkillPackageError`. */
export function formatInvalidSkillPackageMessage(error: InvalidSkillPackageError, locale?: string): string {
  return tForLocale(locale, "panels.skill.invalidPackage", {
    reason: formatInvalidSkillPackageReason(error, locale),
  });
}
