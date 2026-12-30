package com.speedbet.api.superadmin;

/** Wire shapes for the single-active Ghana deposit gateway. No secrets, ever. */
public final class GhanaGatewayDtos {

    private GhanaGatewayDtos() {
    }

    /** Super-admin view: the active gateway plus each rail's readiness. */
    public record ActiveGatewayResponse(
            String gateway,
            boolean akwapayReady,
            boolean veloraReady,
            boolean veloraEnabled,
            boolean onewalletReady,
            boolean onewalletEnabled,
            boolean opustackReady,
            boolean opustackEnabled,
            boolean fastpayReady,
            boolean fastpayEnabled,
            boolean kevpayReady,
            boolean kevpayEnabled) {
    }

    /** Super-admin update: gateway is 'AKWAPAY', 'VELORA', 'ONEWALLET', 'OPUSTACK', 'FASTPAY' or 'KEVPAY'. */
    public record UpdateActiveGatewayRequest(String gateway) {
    }

    /** Customer view: which gateway to deposit through, and whether it is ready. */
    public record DepositGatewayResponse(
            String gateway,
            boolean enabled) {
    }
}
