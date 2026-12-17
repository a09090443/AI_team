package com.zipe.aiteam.runtime;

import com.zipe.aiteam.flow.SystemOperationRunner.Receipt;
import com.zipe.aiteam.review.ResourcePolicy.Preparation;
import java.io.IOException;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** 依固定操作收據決定是否補裝。探測只接受配置的缺少退出碼，其他故障不觸發寫入。 */
public final class ResourcePreparation {
    private ResourcePreparation() {}
    public interface Run { Receipt invoke(String operation) throws IOException; }

    public static String check(Preparation plan, Set<String> granted, Set<String> installed,
                               Run run, BooleanSupplier stopped) throws IOException {
        if (plan == null) return null;
        if (stopped.getAsBoolean() || !granted.contains(plan.probe())) return "準備探測未授權或已停止";
        var probe=run.invoke(plan.probe());
        if (probe.reason()!=null || stopped.getAsBoolean()) return "探測中止 "+probe.id();
        if (probe.exitCode()==0) return null;
        if (probe.exitCode()!=plan.missingExit()) return "未證明缺少，禁止補裝 "+probe.id();
        if (!granted.contains(plan.install())) return "目前執行者未獲授權安裝 "+plan.install();
        if (!installed.add(plan.install())) return "本輪已嘗試補裝，須重新診斷 "+probe.id();
        var setup=run.invoke(plan.install());
        if (setup.reason()!=null || setup.exitCode()!=0 || stopped.getAsBoolean()) return "準備失敗 "+setup.id();
        var checked=run.invoke(plan.probe());
        if (checked.reason()!=null || checked.exitCode()!=0 || stopped.getAsBoolean()) return "準備後仍未通過 "+checked.id();
        return null;
    }
}
