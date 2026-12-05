package com.pilot.core.loop;

import java.util.List;

import com.pilot.core.plan.PlanItem;

/** 一轮结束时的计划快照：全部步骤、已完成数、未完成与阻塞步骤。 */
record PlanSummary(List<PlanItem> plan, int done, List<String> openSteps, List<String> blockedSteps) {
}
