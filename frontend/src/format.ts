// Number and size formatting in the active UI language.

import { getLanguage } from "./i18n";

export function formatInt(value: number): string {
  return Number.isFinite(value) ? Math.round(value).toLocaleString(getLanguage()) : "–";
}

export function formatDecimal(value: number, digits: number): string {
  return value.toLocaleString(getLanguage(), { minimumFractionDigits: digits, maximumFractionDigits: digits });
}

/** Binary units (KiB, MiB, ...), one decimal above 1 KiB. */
export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return "–";
  const units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB"];
  let value = bytes;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return (unit === 0 ? formatInt(value) : formatDecimal(value, 1)) + " " + (units[unit] ?? "B");
}

/** Local date and time of an ISO instant; the raw text if it cannot be parsed. */
export function formatTime(iso: string): string {
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString(getLanguage());
}

/** Replaces {name} placeholders in a template. */
export function fill(template: string, values: Record<string, string | number>): string {
  return template.replace(/\{(\w+)\}/g, (match, name: string) => {
    const value = values[name];
    return value === undefined ? match : String(value);
  });
}
