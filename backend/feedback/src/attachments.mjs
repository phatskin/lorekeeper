import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import path from 'node:path';

export function imageSignatureMatches(mimeType, data) {
  const mime = String(mimeType ?? '').toLowerCase().split(';', 1)[0];
  if (!Buffer.isBuffer(data) || data.length < 4) return false;
  if (mime === 'image/png') return data.subarray(0, 8).equals(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]));
  if (mime === 'image/jpeg' || mime === 'image/jpg') return data[0] === 0xff && data[1] === 0xd8 && data[2] === 0xff;
  if (mime === 'image/gif') return data.subarray(0, 6).toString('ascii') === 'GIF87a' || data.subarray(0, 6).toString('ascii') === 'GIF89a';
  if (mime === 'image/webp') return data.subarray(0, 4).toString('ascii') === 'RIFF' && data.subarray(8, 12).toString('ascii') === 'WEBP';
  return false;
}

export class PrivateAttachmentStore {
  constructor(root) {
    this.root = root;
  }

  async save(reportId, parts, stagingId = crypto.randomUUID()) {
    const reportRoot = path.join(this.root, '.staging', stagingId);
    await fs.mkdir(reportRoot, { recursive: true, mode: 0o700 });
    const saved = [];
    try {
      for (const part of parts) {
        if (!Buffer.isBuffer(part.data) || part.data.length > 5 * 1024 * 1024) throw new Error('attachment_too_large');
        const id = crypto.randomUUID();
        const filePath = path.join(reportRoot, id);
        await fs.writeFile(filePath, part.data, { mode: 0o600, flag: 'wx' });
        saved.push({ id, mimeType: part.mimeType, sizeBytes: part.data.length, path: filePath, sha256: crypto.createHash('sha256').update(part.data).digest('hex') });
      }
      return saved;
    } catch (error) {
      await this.removeStaging(stagingId);
      throw error;
    }
  }

  async promote(stagingId, reportId) {
    const source = path.join(this.root, '.staging', stagingId);
    const destination = path.join(this.root, reportId);
    await fs.mkdir(this.root, { recursive: true, mode: 0o700 });
    try {
      await fs.rename(source, destination);
    } catch (error) {
      if (error?.code === 'EEXIST') throw new Error('attachment_destination_exists');
      throw error;
    }
  }

  async removeStaging(stagingId) {
    await fs.rm(path.join(this.root, '.staging', stagingId), { recursive: true, force: true });
  }

  async remove(reportId) {
    await fs.rm(path.join(this.root, reportId), { recursive: true, force: true });
  }

  async listReportIds() {
    const entries = await fs.readdir(this.root, { withFileTypes: true }).catch((error) => error?.code === 'ENOENT' ? [] : Promise.reject(error));
    return entries.filter((entry) => entry.isDirectory() && entry.name !== '.staging').map((entry) => entry.name);
  }

  async cleanupStaging(olderThanMs, nowMs = Date.now()) {
    const stagingRoot = path.join(this.root, '.staging');
    const entries = await fs.readdir(stagingRoot, { withFileTypes: true }).catch((error) => error?.code === 'ENOENT' ? [] : Promise.reject(error));
    let removed = 0;
    for (const entry of entries.filter((item) => item.isDirectory())) {
      const target = path.join(stagingRoot, entry.name);
      const stat = await fs.stat(target).catch(() => null);
      if (stat && nowMs - stat.mtimeMs >= olderThanMs) {
        await fs.rm(target, { recursive: true, force: true });
        removed += 1;
      }
    }
    return removed;
  }
}
