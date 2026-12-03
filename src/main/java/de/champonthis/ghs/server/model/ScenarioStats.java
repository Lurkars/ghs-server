package de.champonthis.ghs.server.model;

import java.util.HashMap;
import java.util.Map;

import com.google.gson.annotations.JsonAdapter;

import de.champonthis.ghs.server.util.LootMapAdapter;
import de.champonthis.ghs.server.util.Required;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
public class ScenarioStats extends DamageStats {

    private GameScenarioModel scenario;
    private Long timestamp;
    private boolean success;
    private Integer level;
    private Integer difficulty;
    private Integer gold;
    private Integer xp;
    private Integer treasures;
    private Integer rounds;
    @JsonAdapter(value = LootMapAdapter.class, nullSafe = false)
    @Required
    private Map<LootType, Integer> loot = new HashMap<>();
    @Required
    private DamageStats summons = new DamageStats();

}
