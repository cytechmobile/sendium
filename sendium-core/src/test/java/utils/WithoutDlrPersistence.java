package utils;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

public class WithoutDlrPersistence implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("sendium.dlr.persistence.enabled", "false");
    }
}
