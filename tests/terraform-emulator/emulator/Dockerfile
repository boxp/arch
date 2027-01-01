FROM public.ecr.aws/amazonlinux/amazonlinux:2027-minimal@sha256:21c2cc24ccb6ffc74bf134bf53db08b23f16c38bc8d95b070e47e94a666b06cd
COPY aws-emulator.rpm /tmp/aws-emulator.rpm
RUN rpm -i /tmp/aws-emulator.rpm && rm /tmp/aws-emulator.rpm \
    && mkdir -p /home/emulator/.aws/emulator && chown -R 1000 /home/emulator && aws-emulator -v
USER 1000
ENV HOME=/home/emulator EMULATOR_TELEMETRY=off
ENTRYPOINT ["aws-emulator", "-b", "127.0.0.1", "--telemetry", "off"]
