package com.zipe.aiteam.agents;

import com.zipe.aiteam.flow.TeamDefinition.Role;
import java.util.*;
import java.util.function.Function;

/** 在載入時解析所有允許的組合。執行期只查快照，模型回覆不能指定 CLI 或模型名。 */
public record ModelPolicy(String runtime, String model, String reasoningEffort) {
    public ModelPolicy {
        if (runtime == null || !Set.of("codex","claude-code","opencode","antigravity").contains(runtime)
                || model == null || !model.matches("[a-zA-Z0-9][a-zA-Z0-9._:/+@-]*")
                || runtime.equals("opencode") && !model.contains("/")
                || reasoningEffort != null && (!runtime.equals("codex")
                || !Set.of("low","medium","high","xhigh").contains(reasoningEffort)))
            throw new IllegalArgumentException("模型、runtime 或推理強度不相容");
    }

    public Role bind(Role role) {
        return new Role(role.name(),runtime,model,role.prompt(),role.botTokenEnv(),role.appTokenEnv(),
                role.tools(),reasoningEffort,role.capabilities(),role.references());
    }

    static String setting(Function<String,String> env,String key,String fallback) {
        String value=env.apply(key);
        if (value==null) return fallback;
        if (value.isBlank()) throw new IllegalArgumentException("不可空白："+key);
        return value.strip();
    }

    ModelPolicy override(Function<String,String> env,String key) {
        String r=setting(env,key+"_RUNTIME",runtime);
        String m=setting(env,key+"_MODEL",null);
        boolean changed=!runtime.equals(r);
        if (changed && m==null) throw new IllegalArgumentException(key+" 切換 runtime 須同時指定模型");
        String effort=setting(env,key+"_REASONING_EFFORT",setting(env,key+"_EFFORT",changed?null:reasoningEffort));
        return new ModelPolicy(r,m==null?model:m,effort);
    }

    static Map<String,ModelPolicy> resolve(Map<String,ModelPolicy> defaults,Map<String,ModelPolicy> custom,
                                            Function<String,String> env, String profile) {
        if (!defaults.keySet().containsAll(custom.keySet())) throw new IllegalArgumentException("未知的系統工作模型");
        var out=new TreeMap<String,ModelPolicy>();
        defaults.forEach((name,base)->{
            String[] pair=name.split("\\.");
            String agent="AI_TEAM_SYSTEM_"+pair[0].toUpperCase(Locale.ROOT);
            String job=agent+"_"+pair[1].toUpperCase(Locale.ROOT);
            ModelPolicy chosen=custom.getOrDefault(name,base);
            if (!custom.containsKey(name) && profile.equals("quality") && pair[0].equals("coordinator"))
                chosen=defaults.get("coordinator.deep");
            if (!custom.containsKey(name) && profile.equals("economy") && pair[0].equals("coordinator"))
                chosen=defaults.get("coordinator.standard");
            String tier=switch(pair[1]) {
                case "requirement","completion","evidence" -> "standard";
                case "incident","replanning","repair" -> "deep";
                default -> pair[1];
            };
            var bound=chosen.override(env,agent).override(env,agent+"_"+tier.toUpperCase(Locale.ROOT));
            out.put(name,bound.override(env,job));
        });
        return out;
    }
}
