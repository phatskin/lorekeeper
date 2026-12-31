export class SlidingWindowRateLimiter {
  constructor({ limit = 20, windowMs = 60 * 60 * 1000, now = () => Date.now() } = {}) {
    this.limit = limit;
    this.windowMs = windowMs;
    this.now = now;
    this.entries = new Map();
  }

  allow(key) {
    const cutoff = this.now() - this.windowMs;
    const values = (this.entries.get(key) ?? []).filter((timestamp) => timestamp > cutoff);
    if (values.length >= this.limit) {
      this.entries.set(key, values);
      return false;
    }
    values.push(this.now());
    this.entries.set(key, values);
    return true;
  }
}
