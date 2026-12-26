package io.lumnik.hub.connector.rest.soap;

import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class SoapFaultValidatorTest {

    private RestResponse resp(int status, String body) {
        return new RestResponse(status, Map.of(), body, null);
    }

    private static final String FAULT = """
        <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/">
          <soap:Body><soap:Fault>
            <faultcode>Server</faultcode><faultstring>boom</faultstring>
          </soap:Fault></soap:Body>
        </soap:Envelope>""";

    private static final String OK = """
        <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/">
          <soap:Body><Out><Id>a</Id></Out></soap:Body>
        </soap:Envelope>""";

    @Test
    void a_fault_throws_a_permanent_connector_exception_even_on_http_500() {
        assertThatThrownBy(() -> new SoapFaultValidator().validate(resp(500, FAULT)))
            .isInstanceOf(ConnectorException.class)
            .hasMessage("the SOAP service answered a Fault (code Server)");   // its faultstring is its own (#2683)
    }

    /** #2680: a body that is not XML is not a fault: left to the parser's refusal and the status-based retry. */
    @Test
    void a_body_that_is_not_xml_is_not_a_fault() {
        assertThatCode(() -> new SoapFaultValidator().validate(resp(200, "<html><p>login"))).doesNotThrowAnyException();
    }

    @Test
    void a_clean_envelope_passes() {
        assertThatCode(() -> new SoapFaultValidator().validate(resp(200, OK)))
            .doesNotThrowAnyException();
    }

    /**
     * #2683: the Fault's own words — its faultstring, its detail, a 1.2 Reason — are the source's, never served; its code
     * is said when it is one SOAP defines (1.1 and 1.2, prefixed or dotted), never one the service made up.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        1.1 bare           | <soap:Fault><faultcode>Client</faultcode><faultstring>user SENTINEL-7f3 unknown</faultstring></soap:Fault>                        | the SOAP service answered a Fault (code Client)
        1.1 prefixed       | <soap:Fault><faultcode>soap:Client</faultcode><faultstring>SENTINEL-7f3</faultstring></soap:Fault>                              | the SOAP service answered a Fault (code Client)
        1.1 dotted subcode | <soap:Fault><faultcode>soap:Client.Authentication</faultcode><faultstring>SENTINEL-7f3</faultstring></soap:Fault>             | the SOAP service answered a Fault (code Client)
        a service's code   | <soap:Fault><faultcode>ns:SENTINEL-7f3</faultcode><faultstring>SENTINEL-7f3</faultstring></soap:Fault>                           | the SOAP service answered a Fault
        no faultstring     | <soap:Fault><faultcode>Server</faultcode><detail>SENTINEL-7f3</detail></soap:Fault>                                              | the SOAP service answered a Fault (code Server)
        1.2                | <soap:Fault><soap:Code><soap:Value>soap:Sender</soap:Value></soap:Code><soap:Reason><soap:Text>SENTINEL-7f3</soap:Text></soap:Reason></soap:Fault> | the SOAP service answered a Fault (code Sender)
        1.2 subcode        | <soap:Fault><soap:Code><soap:Value>soap:Sender</soap:Value><soap:Subcode><soap:Value>wsse:InvalidSecurityToken</soap:Value></soap:Subcode></soap:Code><soap:Reason><soap:Text>SENTINEL-7f3</soap:Text></soap:Reason></soap:Fault> | the SOAP service answered a Fault (code Sender, InvalidSecurityToken)
        WS-Security        | <soap:Fault><faultcode>wsse:FailedAuthentication</faultcode><faultstring>SENTINEL-7f3</faultstring></soap:Fault>               | the SOAP service answered a Fault (code FailedAuthentication)
        padded             | <soap:Fault><faultcode>  soap:Client  </faultcode><faultstring>SENTINEL-7f3</faultstring></soap:Fault>                          | the SOAP service answered a Fault (code Client)
        typed, attributed  | <soap:Fault><faultcode xsi:type="xsd:string" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">SOAP-ENV:Server</faultcode><faultstring>SENTINEL-7f3</faultstring></soap:Fault> | the SOAP service answered a Fault (code Server)
        """)
    void a_fault_is_said_by_its_soap_code_never_its_words(String shape, String fault, String expected) {
        String body = "<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\"><soap:Body>" + fault
            + "</soap:Body></soap:Envelope>";
        assertThatThrownBy(() -> new SoapFaultValidator().validate(resp(500, body)))
            .isInstanceOf(ConnectorException.class)
            .hasMessage(expected);
    }

    @Test
    void a_non_xml_5xx_body_is_left_for_status_based_retry() {
        // An HTML 503 page is not a SOAP fault — do not turn a retryable transport error permanent.
        assertThatCode(() -> new SoapFaultValidator().validate(resp(503, "<html>down</html>")))
            .doesNotThrowAnyException();
    }
}
