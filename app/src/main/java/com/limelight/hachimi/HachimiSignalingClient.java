package com.limelight.hachimi;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * HTTP client for the Hachimi signaling server using OkHttp 4.12 + Gson 2.10.
 */
public final class HachimiSignalingClient {
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final RequestBody EMPTY_BODY = RequestBody.create(new byte[0], null);

    private final String baseUrl;
    private final String accessToken;
    private final OkHttpClient client;
    private final Gson gson;

    public HachimiSignalingClient(String baseUrl, String accessToken) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("Signaling URL must not be empty");
        }
        String normalized = baseUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        HttpUrl parsed = HttpUrl.parse(normalized);
        if (parsed == null) {
            throw new IllegalArgumentException("Invalid signaling URL: " + baseUrl);
        }
        this.baseUrl = normalized;
        this.accessToken = accessToken == null ? "" : accessToken.trim();
        this.client = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build();
        this.gson = new Gson();
    }

    public HachimiModels.AuthResponse register(String username, String password) throws IOException {
        HachimiModels.AuthCredentialsRequest payload =
                new HachimiModels.AuthCredentialsRequest(username, password);
        Request req = baseBuilder(baseUrl + "/v1/auth/register")
                .post(jsonBody(payload))
                .build();
        return executeJson(req, HachimiModels.AuthResponse.class);
    }

    public HachimiModels.AuthResponse login(String username, String password) throws IOException {
        HachimiModels.AuthCredentialsRequest payload =
                new HachimiModels.AuthCredentialsRequest(username, password);
        Request req = baseBuilder(baseUrl + "/v1/auth/login")
                .post(jsonBody(payload))
                .build();
        return executeJson(req, HachimiModels.AuthResponse.class);
    }

    public void registerDevice(HachimiModels.DeviceSummary device) throws IOException {
        Request req = baseBuilder(baseUrl + "/v1/devices")
                .post(jsonBody(device))
                .build();
        executeNoContent(req);
    }

    public List<HachimiModels.DeviceSummary> listDevices(String userId) throws IOException {
        HttpUrl base = HttpUrl.parse(baseUrl + "/v1/devices");
        if (base == null) {
            throw new IOException("Invalid signaling URL: " + baseUrl);
        }
        HttpUrl.Builder urlBuilder = base.newBuilder();
        if (userId != null && !userId.trim().isEmpty()) {
            urlBuilder.addQueryParameter("user_id", userId.trim());
        }
        Request req = baseBuilder(urlBuilder.build().toString())
                .get()
                .build();
        Type listType = new TypeToken<List<HachimiModels.DeviceSummary>>() {}.getType();
        List<HachimiModels.DeviceSummary> list = executeJson(req, listType);
        return list == null ? Collections.emptyList() : list;
    }

    public HachimiModels.CreateSessionResponse createSession(
            String requesterId,
            String targetId,
            HachimiModels.CurtainConfig curtain
    ) throws IOException {
        HachimiModels.CreateSessionRequest payload = new HachimiModels.CreateSessionRequest(
                requesterId,
                targetId,
                curtain != null ? curtain : HachimiModels.CurtainConfig.virtualDisplayBlackout()
        );
        Request req = baseBuilder(baseUrl + "/v1/sessions")
                .post(jsonBody(payload))
                .build();
        return executeJson(req, HachimiModels.CreateSessionResponse.class);
    }

    public HachimiModels.CreateSessionResponse redeemPairCode(
            String requesterId,
            String pairCode,
            String passcode,
            HachimiModels.CurtainConfig curtain
    ) throws IOException {
        HachimiModels.RedeemPairCodeRequest payload = new HachimiModels.RedeemPairCodeRequest(
                requesterId,
                pairCode,
                passcode,
                curtain != null ? curtain : HachimiModels.CurtainConfig.virtualDisplayBlackout()
        );
        Request req = baseBuilder(baseUrl + "/v1/pair-codes/redeem")
                .post(jsonBody(payload))
                .build();
        return executeJson(req, HachimiModels.CreateSessionResponse.class);
    }

    public void deleteSession(String sessionId) throws IOException {
        HttpUrl base = HttpUrl.parse(baseUrl + "/v1/sessions");
        if (base == null) {
            throw new IOException("Invalid signaling URL: " + baseUrl);
        }
        HttpUrl url = base.newBuilder().addPathSegment(sessionId).build();
        Request req = baseBuilder(url.toString())
                .delete(EMPTY_BODY)
                .build();
        executeNoContent(req);
    }

    private Request.Builder baseBuilder(String url) {
        Request.Builder builder = new Request.Builder().url(url);
        if (!accessToken.isEmpty()) {
            builder.header("Authorization", "Bearer " + accessToken);
        }
        return builder;
    }

    private RequestBody jsonBody(Object payload) {
        return RequestBody.create(gson.toJson(payload), JSON_MEDIA_TYPE);
    }

    private <T> T executeJson(Request request, Type responseType) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            String bodyText = readBodyText(response.body());
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code() + " (" + request.url().encodedPath() + "): " + bodyText);
            }
            if (bodyText.isEmpty()) {
                throw new IOException("Empty response body from " + request.url().encodedPath());
            }
            return gson.fromJson(bodyText, responseType);
        }
    }

    private void executeNoContent(Request request) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            String bodyText = readBodyText(response.body());
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code() + " (" + request.url().encodedPath() + "): " + bodyText);
            }
        }
    }

    private static String readBodyText(ResponseBody body) throws IOException {
        if (body == null) {
            return "";
        }
        return body.string().trim();
    }
}
