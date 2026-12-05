package com.notelab.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.notelab.common.JsonUtil;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/** 编程学习的内置课程与只读运行方案。两份资源各自首次使用时加载。 */
public final class LearningSeed {

    private static final TypeReference<List<Map<String, Object>>> ROWS = new TypeReference<>() {};

    private LearningSeed() {}

    public static List<Map<String, Object>> baseTracks() {
        return Tracks.ROWS;
    }

    public static List<Map<String, Object>> runners() {
        return Runners.ROWS;
    }

    /** 运行方案 id 白名单。 */
    public static List<String> runnerIds() {
        return Runners.IDS;
    }

    private static final class Tracks {
        private static final List<Map<String, Object>> ROWS = load("tracks.json");
    }

    private static final class Runners {
        private static final List<Map<String, Object>> ROWS = load("runners.json");
        private static final List<String> IDS = ROWS.stream().map(row -> (String) row.get("id")).toList();
    }

    private static List<Map<String, Object>> load(String name) {
        String resource = "/learning/" + name;
        try (InputStream input = LearningSeed.class.getResourceAsStream(resource)) {
            if (input == null) throw new IllegalStateException("缺少内置学习资源：" + resource);
            return List.copyOf(JsonUtil.MAPPER.readValue(input, ROWS));
        } catch (IOException e) {
            throw new IllegalStateException("无法加载内置学习资源：" + resource, e);
        }
    }
}
