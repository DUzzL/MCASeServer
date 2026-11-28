package de.mcaseserver.web.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.mcaseserver.web.ServerBridge;
import de.mcaseserver.web.auth.Account;
import de.mcaseserver.web.auth.AuthService;
import de.mcaseserver.web.auth.OpSnapshot;
import de.mcaseserver.web.auth.PasswordHasher;
import de.mcaseserver.web.auth.SecureTokens;
import de.mcaseserver.web.auth.Session;
import de.mcaseserver.web.auth.qr.QrSvg;
import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.Request;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.http.StaticAssets;

/** Authentication and account endpoints, plus the SPA entry routes. */
public final class AuthApi {
	private static final int MAX_NAME = 16;
	private static final int MAX_PASSWORD_CHARS = PasswordHasher.MAX_PASSWORD_LENGTH * 2;

	private final AuthService auth;
	private final ServerBridge bridge;
	private final StaticAssets assets;
	private Dispatcher dispatcher;

	public AuthApi(AuthService auth, ServerBridge bridge, StaticAssets assets) {
		this.auth = auth;
		this.bridge = bridge;
		this.assets = assets;
	}

	/** The dispatcher is needed for cookie formatting and is created after the router. */
	public void bind(Dispatcher dispatcher) {
		this.dispatcher = dispatcher;
	}

	public void register(Router router) {
		for (String spaRoute : new String[] {"/", "/login", "/setup"}) {
			router.get(spaRoute, Access.PUBLIC, this::index);
		}
		router.post("/api/auth/login", Access.PUBLIC, this::login);
		router.post("/api/auth/setup", Access.PUBLIC, this::setup);
		router.post("/api/auth/token-login", Access.PUBLIC, this::tokenLogin);
		router.post("/api/auth/logout", Access.SESSION_ALLOW_RESTRICTED, this::logout);
		router.post("/api/auth/step-up", Access.SESSION, this::stepUp);
		router.get("/api/me", Access.SESSION_ALLOW_RESTRICTED, this::me);
		router.post("/api/me/totp/begin", Access.SESSION_ALLOW_RESTRICTED, this::totpBegin);
		router.post("/api/me/totp/confirm", Access.SESSION_ALLOW_RESTRICTED, this::totpConfirm);
		router.post("/api/me/password", Access.SESSION, this::changePassword);
	}

	private Response index(Request request) {
		StaticAssets.Asset asset = assets.get("/index.html");
		if (asset == null) {
			return Response.text(503, "panel assets missing");
		}
		return new Response(200, asset.contentType(), asset.body()).header("Cache-Control", "no-store");
	}

	private Response login(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		AuthService.Outcome outcome = auth.login(body.string("name", MAX_NAME), body.string("password", MAX_PASSWORD_CHARS),
				body.string("totp", 6), request.client());
		return sessionResponse(request, outcome);
	}

	private Response setup(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		AuthService.Outcome outcome = auth.setup(body.string("token", SecureTokens.TOKEN_CHARS),
				body.string("password", MAX_PASSWORD_CHARS), request.client());
		return sessionResponse(request, outcome);
	}

	private Response tokenLogin(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		return sessionResponse(request, auth.tokenLogin(body.string("token", SecureTokens.TOKEN_CHARS), request.client()));
	}

	private Response logout(Request request) {
		auth.logout(request.session(), request.client());
		return Response.noContent().header("Set-Cookie", dispatcher.clearCookie(request));
	}

	private Response stepUp(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		AuthService.Outcome outcome = auth.stepUp(request.session(), body.string("password", MAX_PASSWORD_CHARS),
				body.string("totp", 6), request.client());
		if (outcome instanceof AuthService.Outcome.Failure failure) {
			return failure(failure);
		}
		JsonObject json = new JsonObject();
		json.addProperty("ok", true);
		json.addProperty("validSeconds", auth.settings().stepUpDuration().toSeconds());
		return Response.json(200, json);
	}

	private Response me(Request request) {
		Session session = request.session();
		OpSnapshot.Op op = bridge.ops().get(session.account());
		Account account = auth.account(session.account());
		JsonObject json = new JsonObject();
		json.addProperty("uuid", session.account().toString());
		json.addProperty("name", op == null ? "" : op.name());
		json.addProperty("permissionLevel", op == null ? 0 : op.level());
		json.addProperty("hasPassword", account != null && account.hasPassword());
		json.addProperty("totpEnabled", account != null && account.totpEnabled());
		json.addProperty("totpRequired", auth.settings().requireTotp());
		json.addProperty("restricted", session.restricted());
		json.addProperty("loginMethod", session.method().name().toLowerCase(java.util.Locale.ROOT));
		json.addProperty("csrf", session.csrfToken());
		JsonArray warnings = new JsonArray();
		if (!request.secure()) {
			warnings.add(request.peer().isLoopbackAddress() && !request.forwarded() ? "loopback_http" : "insecure_http");
		}
		json.add("warnings", warnings);
		return Response.json(200, json);
	}

	private Response totpBegin(Request request) {
		AuthService.TotpEnrollment enrollment = auth.beginTotp(request.session());
		if (enrollment == null) {
			return Response.error(409, "totp_already_enabled");
		}
		JsonObject json = new JsonObject();
		json.addProperty("secret", enrollment.secretBase32());
		json.addProperty("uri", enrollment.otpauthUri());
		json.addProperty("qrSvg", QrSvg.toSvg(enrollment.otpauthUri(), 2));
		return Response.json(200, json);
	}

	private Response totpConfirm(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		return sessionResponse(request, auth.confirmTotp(request.session(), body.string("code", 6), request.client()));
	}

	private Response changePassword(Request request) throws JsonBody.Malformed {
		JsonBody body = JsonBody.parse(request.body());
		AuthService.Outcome outcome = auth.changePassword(request.session(),
				body.string("currentPassword", MAX_PASSWORD_CHARS), body.string("newPassword", MAX_PASSWORD_CHARS),
				body.string("totp", 6), request.client());
		return sessionResponse(request, outcome);
	}

	private Response sessionResponse(Request request, AuthService.Outcome outcome) {
		if (outcome instanceof AuthService.Outcome.Failure failure) {
			return failure(failure);
		}
		AuthService.Outcome.Success success = (AuthService.Outcome.Success) outcome;
		JsonObject json = new JsonObject();
		json.addProperty("ok", true);
		json.addProperty("csrf", success.issued().session().csrfToken());
		json.addProperty("totpEnrollmentRequired", success.totpEnrollmentRequired());
		return Response.json(200, json).header("Set-Cookie",
				dispatcher.sessionCookieHeader(request, success.issued().rawId()));
	}

	private static Response failure(AuthService.Outcome.Failure failure) {
		Response response = Response.error(failure.httpStatus(), failure.code());
		if (!failure.retryAfter().isZero()) {
			response.header("Retry-After", Long.toString(Math.max(1, failure.retryAfter().toSeconds())));
		}
		return response;
	}
}
