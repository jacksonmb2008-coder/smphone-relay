# The SMPhone relay. The jars in lib/ are built from the code in source/.
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY lib/ lib/
# Render tells the relay which port to use through $PORT.
ENV PORT=10000
EXPOSE 10000
CMD ["sh", "-c", "exec java -Djava.net.preferIPv4Stack=true -Xmx256m -cp 'lib/*' smphone.relay.Relay --data /tmp/smphone/users.json --test-friend"]
