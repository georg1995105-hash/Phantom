// Disposable Android shell client: one connected UDP socket for its complete life.
#include <arpa/inet.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/random.h>
#include <sys/types.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <time.h>
#include <poll.h>
#include <errno.h>
static int64_t ms(void){struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);return (int64_t)t.tv_sec*1000+t.tv_nsec/1000000;}
struct pkt {unsigned char marker[8]; uint64_t nonce; uint32_t seq; unsigned char sample[100];};
int main(int ac,char**av){
 if(ac!=2)return 2;int limit=atoi(av[1]);if(limit<1||limit>9000)return 2;
 int fd=socket(AF_INET,SOCK_DGRAM|SOCK_CLOEXEC,0);if(fd<0)return 3;
 struct sockaddr_in dst={.sin_family=AF_INET,.sin_port=htons(34306)};
 inet_pton(AF_INET,"198.18.0.1",&dst.sin_addr);
 if(connect(fd,(struct sockaddr*)&dst,sizeof(dst)))return 4;
 uint64_t nonce;if(getrandom(&nonce,sizeof nonce,0)!=(ssize_t)sizeof nonce)return 5;
 struct pkt p={0},q;memcpy(p.marker,"PH-AUD1!",8);p.nonce=nonce;
 for(size_t j=0;j<sizeof p.sample;j++)p.sample[j]=(unsigned char)(j^((nonce>>(8*(j%8)))&255));
 setvbuf(stdout,NULL,_IOLBF,0);int64_t next=ms();int sent=0;
 while(sent<limit||ms()<next+200){
   int64_t now=ms();
   if(sent<limit&&now>=next){ p.seq=htonl(++sent);(void)send(fd,&p,sizeof(p),0);next=now+40; }
   struct pollfd f={.fd=fd,.events=POLLIN};int w=sent<limit?(int)(next-ms()):20;if(w<0)w=0;
   if(poll(&f,1,w)>0&&(f.revents&(POLLIN|POLLERR))){
     ssize_t nr=recv(fd,&q,sizeof(q),MSG_DONTWAIT);
     if(nr==(ssize_t)sizeof(q)&&!memcmp(p.marker,q.marker,8)&&q.nonce==nonce&&!memcmp(p.sample,q.sample,sizeof p.sample)){
       unsigned seq=ntohl(q.seq);if(seq&&seq<=(unsigned)sent)printf("ACK %u %u %lld\n",seq,(unsigned)sent,(long long)ms());
     }
   }
 }
 close(fd);return 0;
}
