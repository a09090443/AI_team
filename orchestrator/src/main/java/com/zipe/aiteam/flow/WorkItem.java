package com.zipe.aiteam.flow;

import java.util.List;
import java.util.Map;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/**
 * 任務導向工作圖的一個工作項，是配置節點（{@link TeamDefinition.Node}）的投影。
 *
 * <p>和 Node 的差別在於觀點：Node 是「流程圖上的一格」，WorkItem 是「要由某個角色完成、
 * 且在某些前置工作完成後才能開始的一份工作」。兩者一一對應，既有配置因此等於一張退化的工作圖
 * （多為線性鏈或淺 DAG），這是後續動態拆解、依賴排程、觀察者與平行化的共同模型。</p>
 *
 * <p>本階段（A1）只做投影，不驅動執行、不改變任何既有行為。{@link #objective} 與
 * {@link #acceptanceRefs} 在投影時為空，留給之後的 planner 階段（動態拆解）填入任務專屬目標；
 * 它們是觀察者判斷「是否偏離」的基準線。</p>
 *
 * @param id             工作項 ID，等同節點 ID
 * @param kind           AGENT／APPROVAL／END；非 AGENT 時 role／gate／scope 為 null
 * @param role           執行角色 ID；APPROVAL／END 為 null
 * @param gate           工作契約；非 AGENT 為 null
 * @param scope          權限政策；非 AGENT 為 null
 * @param workspace      是否需要獨立工作區寫入
 * @param dependsOn      依賴的工作項 ID（來自 {@code node.requires()}）：這些全部取得有效結果後本項才能開始。
 *                       這是排程與平行判斷的唯一依據（「要等哪一步完成才能進行」），保證無環。
 * @param sequentialNext 預設往前的控制邊（來自 {@code node.next()}）：循序流程由這條邊表達。
 * @param blocked        受阻時的去處（來自 {@code node.blocked()}）
 * @param routes         具名分支（來自 {@code node.routes()}）；控制流可含環（分流↔實作），不算依賴
 * @param candidateRoles 可承接本階段的角色集合（來自 {@code node.candidateRoles()}）；自主派工用
 * @param objective      本工作項的任務專屬目標；投影時為 null，planner 階段填入
 * @param acceptanceRefs 本工作項連結的需求／驗收項目 ID；投影時為空，planner 階段填入
 */
public record WorkItem(String id, Kind kind, String role, Gate gate, Scope scope, boolean workspace,
                       List<String> dependsOn, String sequentialNext, String blocked, Map<String, String> routes,
                       List<String> candidateRoles, String objective, List<String> acceptanceRefs) {

    /** 由配置節點投影出一個工作項；依賴邊直接取 {@code requires()}，目標與驗收連結留空（planner 之後填）。 */
    static WorkItem fromNode(String id, Node node) {
        boolean agent = node.kind() == Kind.AGENT;
        return new WorkItem(id, node.kind(),
                agent ? node.role() : null,
                agent ? node.gate() : null,
                agent ? node.scope() : null,
                node.workspace(),
                node.requires() == null ? List.of() : List.copyOf(node.requires()),
                node.next(), node.blocked(),
                node.routes() == null ? null : Map.copyOf(node.routes()),
                node.candidateRoles() == null ? null : List.copyOf(node.candidateRoles()),
                null, List.of());
    }
}
