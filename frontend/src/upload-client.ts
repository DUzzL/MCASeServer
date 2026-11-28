// Chunked upload of a ZIP archive: begin -> pieces (sequential, base64 in JSON) -> finish, which starts the server's
// "upload" job. The file is read piece by piece, never as a whole. Cancelling stops after the current piece and deletes
// the partial upload on the server.

import { post } from "./api";
import { parseUploadBegin, parseUploadReceived } from "./ops";
import { bytesToBase64, pieceRanges } from "./write-ops";

export type UploadOutcome =
  /** All pieces are on the server; `job` is the snapshot of the checking job (pass it to JobsController.track). */
  | { kind: "sent"; uploadId: string; job: unknown }
  | { kind: "cancelled" }
  | { kind: "error"; code: string };

export class UploadTask {
  private cancelRequested = false;
  private uploadId = "";

  constructor(private readonly file: File) {}

  /** Stops after the piece in flight; the partial upload is deleted on the server. */
  cancel(): void {
    this.cancelRequested = true;
  }

  async run(onProgress: (sent: number, total: number) => void): Promise<UploadOutcome> {
    const size = this.file.size;
    if (size <= 0) return { kind: "error", code: "bad_upload_request" };
    const begun = await post<unknown>("/api/uploads/begin", { name: this.file.name, size });
    if (!begun.ok) return { kind: "error", code: begun.error.code };
    const info = parseUploadBegin(begun.data);
    if (info === null) return { kind: "error", code: "generic" };
    this.uploadId = info.uploadId;
    onProgress(0, size);
    // Pieces are sized by the server (never larger than its request limit allows); an unusable size aborts.
    const ranges = pieceRanges(size, info.pieceBytes);
    if (ranges.length === 0) return this.abort("generic");
    for (const range of ranges) {
      if (this.cancelRequested) return this.abortCancelled();
      let data: string;
      try {
        data = bytesToBase64(new Uint8Array(await this.file.slice(range.offset, range.offset + range.length).arrayBuffer()));
      } catch {
        return this.abort("upload_failed"); // the file became unreadable (e.g. it changed on disk)
      }
      const sent = await post<unknown>("/api/uploads/chunk", { uploadId: this.uploadId, offset: range.offset, data });
      if (!sent.ok) return this.abort(sent.error.code);
      if (parseUploadReceived(sent.data) !== range.offset + range.length) return this.abort("upload_out_of_order");
      onProgress(range.offset + range.length, size);
    }
    if (this.cancelRequested) return this.abortCancelled();
    const finished = await post<unknown>("/api/uploads/finish", { uploadId: this.uploadId });
    if (!finished.ok) return this.abort(finished.error.code);
    return { kind: "sent", uploadId: this.uploadId, job: finished.data };
  }

  private async abort(code: string): Promise<UploadOutcome> {
    await this.discard();
    // A plain 413 (no error body) comes from the HTTP layer; for an upload it can only mean a piece or file that is too large.
    return { kind: "error", code: code === "http_413" ? "upload_too_large" : code };
  }

  private async abortCancelled(): Promise<UploadOutcome> {
    await this.discard();
    return { kind: "cancelled" };
  }

  /** Best effort: remove the partial upload. */
  private async discard(): Promise<void> {
    if (this.uploadId !== "") await post<unknown>("/api/uploads/delete", { uploadId: this.uploadId });
  }
}
