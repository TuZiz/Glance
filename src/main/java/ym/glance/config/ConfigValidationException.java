package ym.glance.config;

public final class ConfigValidationException extends Exception {
    private final String file;
    private final String path;
    private final String invalidValue;

    public ConfigValidationException(String file, String path, String invalidValue) {
        super("配置校验失败 [" + file + " -> " + path + "]: " + invalidValue);
        this.file = file;
        this.path = path;
        this.invalidValue = invalidValue;
    }

    public ConfigValidationException(String file, String path, String invalidValue, Throwable cause) {
        super("配置校验失败 [" + file + " -> " + path + "]: " + invalidValue, cause);
        this.file = file;
        this.path = path;
        this.invalidValue = invalidValue;
    }

    public String file() {
        return file;
    }

    public String path() {
        return path;
    }

    public String invalidValue() {
        return invalidValue;
    }
}
