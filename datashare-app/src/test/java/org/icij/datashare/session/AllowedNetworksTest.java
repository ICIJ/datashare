package org.icij.datashare.session;

import org.junit.Test;
import java.net.InetAddress;
import static org.fest.assertions.Assertions.assertThat;

public class AllowedNetworksTest {
    @Test
    public void test_cidr_matching_ipv4() throws Exception {
        // /0 matches everything
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("192.168.1.1"), "0.0.0.0/0")).isTrue();

        // /32 matches exact address
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("10.0.0.1"), "10.0.0.1/32")).isTrue();
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("10.0.0.2"), "10.0.0.1/32")).isFalse();

        // /24 subnet boundary
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("192.168.1.254"), "192.168.1.0/24")).isTrue();
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("192.168.2.1"), "192.168.1.0/24")).isFalse();

        // /16 subnet
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("172.16.255.255"), "172.16.0.0/16")).isTrue();
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("172.17.0.0"), "172.16.0.0/16")).isFalse();
    }

    @Test
    public void test_cidr_matching_ipv6() throws Exception {
        // Loopback
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("::1"), "::1/128")).isTrue();
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("::2"), "::1/128")).isFalse();

        // /64 prefix
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("fe80::1"), "fe80::/64")).isTrue();
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("fe80::ffff:ffff:ffff:ffff"), "fe80::/64")).isTrue();

        // IPv4 vs IPv6 mismatch
        assertThat(AllowedNetworks.isInSubnet(
                InetAddress.getByName("127.0.0.1"), "::1/128")).isFalse();
    }
}
