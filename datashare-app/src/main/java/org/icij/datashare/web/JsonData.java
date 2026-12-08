package org.icij.datashare.web;

import java.util.Map;
import java.util.Properties;

public class JsonData {
    public Map<String, Object> data;

    public Object get(String key) {
        return data.get(key);
    }

    public Properties asProperties() {
        Properties properties = new Properties();
        data.forEach((key, value) -> properties.setProperty(key, value.toString()));
        return properties;
    }

    public boolean asBoolean(String key) {
        return (boolean) get(key);
    }
}
