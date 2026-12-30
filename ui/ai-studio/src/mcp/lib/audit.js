// The check of the audit trail over a long period takes several calls: each one goes on from where the last one
// stopped (`next`), and their reports add up to the one of the whole period.

const sum = (a, b, key) => (a[key] || 0) + (b[key] || 0);

const mergeTrail = (a, b) => {
  const altered = sum(a, b, 'altered');
  return {
    ...b,
    checked: sum(a, b, 'checked'),
    rows: sum(a, b, 'rows'),
    altered,
    waiting_signature: sum(a, b, 'waiting_signature'),
    seals: [...a.seals, ...b.seals],
    intact: !!b.complete && altered === 0,
  };
};

const mergeAnchors = (a, b) => {
  const altered = sum(a, b, 'altered');
  const issues = [...new Set([...(a.issues || []), ...(b.issues || [])])];
  return { ...b, checked: sum(a, b, 'checked'), altered, anchors: [...a.anchors, ...b.anchors], issues, intact: !!b.complete && altered === 0 && issues.length === 0 };
};

export function mergeReports(a, b) {
  if (!a) return b;
  const trails = b.trails.map((t) => {
    const before = a.trails.find((x) => x.trail === t.trail);
    return before ? mergeTrail(before, t) : t;
  });
  const anchors = a.anchors && b.anchors ? mergeAnchors(a.anchors, b.anchors) : b.anchors;
  return { ...b, trails, anchors, intact: !!b.complete && trails.every((t) => t.intact) && (!anchors || anchors.intact) };
}

const advanced = (a, b) => !a || Object.keys(b.next || {}).some((k) => b.next[k] > (a.next || {})[k]);

/**
 * Checks a whole period: `call(after)` checks a part of it, `onReport` gets the report so far after each part and
 * answers false to stop there. A report that is not `complete` says nothing yet of the end of the period.
 */
export async function checkPeriod(call, onReport) {
  let report = null;
  for (;;) {
    const part = await call(report ? report.next : undefined);
    const moved = advanced(report, part);
    report = mergeReports(report, part);
    if (onReport(report) === false || report.complete || !moved) return report;
  }
}
