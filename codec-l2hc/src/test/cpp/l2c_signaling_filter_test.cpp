#include "l2c_signaling_filter.h"

#include <cassert>
#include <cstring>
#include <vector>

using namespace l2hc::echo;

namespace {

struct Captured {
    uint8_t code;
    uint8_t id;
    std::vector<uint8_t> payload;
};

}  // namespace

int main() {
    // 1) Normal non-Hiecho L2CAP command + standard non-Huawei Echo Req -> 0 extracted (fast path).
    {
        const uint8_t pdu[] = {
            0x04, 0x01, 0x04, 0x00, 0x40, 0x00, 0x00, 0x00,  // Config Req
            0x08, 0x02, 0x04, 0x00, 0xDE, 0xAD, 0xBE, 0xEF,  // Standard Echo Req (not 0x3F)
        };
        uint8_t pass[64] = {};
        uint16_t pass_len = 99;
        size_t calls = 0;
        const size_t n = split_l2cap_signaling_pdu(
            pdu, sizeof(pdu), pass, sizeof(pass), &pass_len,
            [&](uint8_t, uint8_t, const uint8_t*, uint16_t) { ++calls; });
        assert(n == 0 && calls == 0 && pass_len == 0);
    }

    // 2) Single Hiecho Echo Req (0x08 with 0x3F payload) -> extracted, 0 passthrough bytes.
    {
        const uint8_t pdu[] = {
            0x08, 0x15, 0x06, 0x00, 0x3F, 0x05, 0x01, 0x09, 0x00, 0x00,
        };
        uint8_t pass[64] = {};
        uint16_t pass_len = 99;
        std::vector<Captured> got;
        const size_t n = split_l2cap_signaling_pdu(
            pdu, sizeof(pdu), pass, sizeof(pass), &pass_len,
            [&](uint8_t code, uint8_t id, const uint8_t* payload, uint16_t len) {
                got.push_back({code, id, std::vector<uint8_t>(payload, payload + len)});
            });
        assert(n == 1 && got.size() == 1 && pass_len == 0);
        assert(got[0].code == 0x08 && got[0].id == 0x15);
        assert(got[0].payload.size() == 6 && got[0].payload[0] == 0x3F);
    }

    // 3) Single Hiecho Echo Rsp (0x09 with 0xF3 payload) -> extracted, 0 passthrough bytes.
    {
        const uint8_t pdu[] = {
            0x09, 0x22, 0x05, 0x00, 0xF3, 0x01, 0x01, 0xAA, 0xBB,
        };
        uint8_t pass[64] = {};
        uint16_t pass_len = 99;
        std::vector<Captured> got;
        const size_t n = split_l2cap_signaling_pdu(
            pdu, sizeof(pdu), pass, sizeof(pass), &pass_len,
            [&](uint8_t code, uint8_t id, const uint8_t* payload, uint16_t len) {
                got.push_back({code, id, std::vector<uint8_t>(payload, payload + len)});
            });
        assert(n == 1 && got.size() == 1 && pass_len == 0);
        assert(got[0].code == 0x09 && got[0].id == 0x22 && got[0].payload[0] == 0xF3);
    }

    // 4) Bundled PDU: [ConnReq][HiechoEchoReq][InfoReq] -> Hiecho stripped, neighbors preserved.
    {
        const uint8_t cmd1[] = {0x02, 0x03, 0x04, 0x00, 0x19, 0x00, 0x41, 0x00};
        const uint8_t hiecho[] = {0x08, 0x04, 0x05, 0x00, 0x3F, 0x01, 0x01, 0x12, 0x34};
        const uint8_t cmd3[] = {0x0A, 0x05, 0x02, 0x00, 0x02, 0x00};
        uint8_t pdu[sizeof(cmd1) + sizeof(hiecho) + sizeof(cmd3)];
        std::memcpy(pdu, cmd1, sizeof(cmd1));
        std::memcpy(pdu + sizeof(cmd1), hiecho, sizeof(hiecho));
        std::memcpy(pdu + sizeof(cmd1) + sizeof(hiecho), cmd3, sizeof(cmd3));

        uint8_t pass[64] = {};
        uint16_t pass_len = 0;
        std::vector<Captured> got;
        const size_t n = split_l2cap_signaling_pdu(
            pdu, sizeof(pdu), pass, sizeof(pass), &pass_len,
            [&](uint8_t code, uint8_t id, const uint8_t* payload, uint16_t len) {
                got.push_back({code, id, std::vector<uint8_t>(payload, payload + len)});
            });
        assert(n == 1 && got.size() == 1);
        assert(got[0].id == 0x04 && got[0].payload.size() == 5);
        assert(pass_len == sizeof(cmd1) + sizeof(cmd3));
        assert(std::memcmp(pass, cmd1, sizeof(cmd1)) == 0);
        assert(std::memcmp(pass + sizeof(cmd1), cmd3, sizeof(cmd3)) == 0);
    }

    // 5) Malformed / truncated command length -> returns 0 so stock stack handles error.
    {
        const uint8_t bad[] = {0x08, 0x01, 0x20, 0x00, 0x3F, 0x05, 0x01};
        uint8_t pass[64] = {};
        uint16_t pass_len = 99;
        size_t calls = 0;
        const size_t n = split_l2cap_signaling_pdu(
            bad, sizeof(bad), pass, sizeof(pass), &pass_len,
            [&](uint8_t, uint8_t, const uint8_t*, uint16_t) { ++calls; });
        assert(n == 0 && calls == 0 && pass_len == 0);
    }

    return 0;
}
