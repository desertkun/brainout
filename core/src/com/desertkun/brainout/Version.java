package com.desertkun.brainout;

public class Version
{
    public static final String VERSION = "valpha2";
    public static final String TAG = "master";

    /**
     * Address of the environment (backend discovery) service.
     *
     * Can be pointed at a self-hosted backend by setting the system property
     * "brainout.server.domain" to that domain: the environment service is then
     * resolved as https://env.<domain>. Without the property, the official
     * brainout.org backend is used. Both the client and the server resolve this
     * value the same way, so passing the property to both keeps them consistent.
     *
     * For a fully self-hosted platform the environment service location can be
     * given verbatim (scheme + host + port) via the "brainout.env.service"
     * system property, which takes precedence over the domain resolution.
     */
    public static final String ENV_SERVICE = resolveEnvService();

    private static String resolveEnvService()
    {
        // Full-URL override for a self-hosted platform: takes precedence over the
        // domain resolution below. Set via -Dbrainout.env.service=<url> (or via the
        // platform.properties hook in the Steam launcher).
        String service = System.getProperty("brainout.env.service");

        if (service != null && !service.trim().isEmpty())
            return service.trim();

        String domain = System.getProperty("brainout.server.domain");

        if (domain != null && !domain.trim().isEmpty())
            return "https://env." + domain.trim();

        return "https://env.brainout.org";
    }
}
