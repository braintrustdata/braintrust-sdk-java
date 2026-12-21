package dev.braintrust;

/** Internal HTTP identification for requests to Braintrust. */
public final class BraintrustUserAgent {
    public static final String HEADER_NAME = "X-BT-User-Agent";
    public static final String PRODUCT =
            "braintrust-sdk-java/" + SDKMain.loadVersionFromProperties();

    private BraintrustUserAgent() {}
}
