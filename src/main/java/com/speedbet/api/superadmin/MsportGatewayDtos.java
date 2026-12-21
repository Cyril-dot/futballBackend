package com.speedbet.api.superadmin;

/** Wire shapes for the MSport single-active Ghana deposit gateway. No secrets, ever. */
public final class MsportGatewayDtos {

    private MsportGatewayDtos() {
    }

    /** Super-admin view: the active gateway plus each rail's readiness. */
    public record ActiveGatewayResponse(
            String gateway,
            boolean akwapayReady,
            boolean paygateReady) {
    }

    /** Super-admin update: gateway is 'AKWAPAY' or 'PAYGATE'. */
    public record UpdateActiveGatewayRequest(String gateway) {
    }
}
