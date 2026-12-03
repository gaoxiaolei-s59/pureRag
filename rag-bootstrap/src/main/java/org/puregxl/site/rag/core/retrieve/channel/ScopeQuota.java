package org.puregxl.site.rag.core.retrieve.channel;

/** 每路额度是跨库汇总的候选上限。定向路至少保留一条，即使补充比例过大。 */
public record ScopeQuota(int primary, int supplement) {
    public static ScopeQuota split(RetrievalScope scope, int budget, double supplementRatio) {
        if (budget <= 1 || !scope.directed() || scope.supplementCollections().isEmpty() || !(supplementRatio > 0)) {
            return new ScopeQuota(Math.max(0, budget), 0);
        }
        int supplement = Math.min(budget - 1, Math.max(1, (int) Math.round(budget * Math.min(1.0, supplementRatio))));
        return new ScopeQuota(budget - supplement, supplement);
    }
}
