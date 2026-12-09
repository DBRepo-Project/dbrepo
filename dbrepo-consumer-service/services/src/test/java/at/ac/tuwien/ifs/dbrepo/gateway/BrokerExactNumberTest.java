package at.ac.tuwien.ifs.dbrepo.gateway;

import at.ac.tuwien.ifs.dbrepo.config.RabbitConfig;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageListener;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class BrokerExactNumberTest {

    @Test
    void decimalDigitsSurviveTheConsumer() throws Exception {
        DataServiceGateway gateway = mock(DataServiceGateway.class);
        RabbitConfig config = new RabbitConfig(new ObjectMapper(), gateway);
        ReflectionTestUtils.setField(config, "queueName", "synthetic");
        ReflectionTestUtils.setField(config, "minConcurrent", 1);
        ReflectionTestUtils.setField(config, "maxConcurrent", 1);
        ReflectionTestUtils.setField(config, "requeueRejected", false);
        ReflectionTestUtils.setField(config, "connectionTimeout", 100);
        MessageListener listener = (MessageListener) config.container(mock(ConnectionFactory.class)).getMessageListener();
        UUID database = UUID.randomUUID(), table = UUID.randomUUID();
        MessageProperties properties = new MessageProperties();
        properties.setReceivedRoutingKey("dbrepo." + database + "." + table);
        properties.setReceivedUserId("publisher");
        String body = "{\"amount\":12345678901234567.12345678901234567890,\"count\":18446744073709551615}";

        listener.onMessage(new Message(body.getBytes(StandardCharsets.UTF_8), properties));

        ArgumentCaptor<TupleDto> tuple = ArgumentCaptor.forClass(TupleDto.class);
        verify(gateway).insertRawTuple(eq(database), eq(table), tuple.capture(), eq("publisher"));
        assertEquals(new BigDecimal("12345678901234567.12345678901234567890"), tuple.getValue().getData().get("amount"));
        assertEquals(new java.math.BigInteger("18446744073709551615"), tuple.getValue().getData().get("count"));
        /* the tuple goes to the Data Service as JSON: the digits must survive writing too */
        String sent = new ObjectMapper().writeValueAsString(tuple.getValue());
        assertTrue(sent.contains("\"amount\":12345678901234567.12345678901234567890"), sent);
        assertTrue(sent.contains("\"count\":18446744073709551615"), sent);
    }

}
