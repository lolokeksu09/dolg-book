import dev.ventry.raschet.bridge.NativeLedger;
import java.util.Arrays;

public final class NativeAnalyticsSmoke {
    public static void main(String[] args) {
        System.load(new java.io.File(args[0]).getAbsolutePath());
        long N=NativeLedger.NONE;
        long[] rows={1,0,1,35000,N,0,1,2,0,2,10000,N,0,2,3,0,3,10000,N,2,4};
        long[] out=new long[17+18+4*10];
        if(NativeLedger.compute(5,rows,1,1,3,0,out)!=0)throw new AssertionError("Analytics JNI failed");
        long[] expected={0,25000,35000,10000,0,0,1,1,0,0,35000,10000,1,1,35000,2,2};
        if(!Arrays.equals(Arrays.copyOf(out,17),expected))throw new AssertionError(Arrays.toString(out));
        if(out[17+18+9]!=35000||out[17+18+19]!=25000)throw new AssertionError("Daily balance");
        long[] invalid=rows.clone();invalid[14]=1;
        if(NativeLedger.compute(5,invalid,1,1,3,0,out)==0)throw new AssertionError("Duplicate accepted");
        for(int count:new int[]{1000,10000,100000}){
            int owners=100;
            long[] book=new long[count*7];
            for(int i=0;i<count;i++){
                int p=i*7;book[p]=i+1;book[p+1]=i%owners;book[p+2]=1;book[p+3]=100;
                book[p+4]=N;book[p+6]=1;
            }
            long[] result=new long[17+owners*18+10];
            long[] elapsed=new long[3];
            for(int i=-1;i<3;i++){
                long start=System.nanoTime();
                int status=NativeLedger.compute(5,book,owners,1,1,-1,result);
                long duration=System.nanoTime()-start;
                if(status!=0||result[1]!=100L*count||result[6]!=count||result[12]!=count)
                    throw new AssertionError("Large book count="+count+" status="+status);
                if(i>=0)elapsed[i]=duration;
            }
            Arrays.sort(elapsed);
            System.out.printf("NATIVE_ANALYTICS_BENCH rows=%d median_ms=%.3f%n",count,elapsed[1]/1000000.0);
        }
        System.out.println("NATIVE_ANALYTICS_HOST_PASS");
    }
}
